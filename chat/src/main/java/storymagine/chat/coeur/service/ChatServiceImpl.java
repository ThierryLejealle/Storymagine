package storymagine.chat.coeur.service;

import storymagine.chat.coeur.domaine.agent.chatsummarizer.ChatSummarizer;
import storymagine.chat.coeur.domaine.activity.CastActivity;
import storymagine.chat.coeur.domaine.activity.NpcMode;
import storymagine.chat.coeur.domaine.pick.PickDraws;
import storymagine.chat.coeur.domaine.validation.ScenarioIssue;
import storymagine.chat.coeur.domaine.validation.ScenarioReport;
import storymagine.chat.coeur.domaine.validation.ScenarioValidationException;
import storymagine.chat.coeur.domaine.validation.ScenarioValidator;
import storymagine.chat.coeur.domaine.agent.chatsummarizer.ChatSummarizerInput;
import storymagine.chat.coeur.domaine.agent.nextactreadiness.NextActReadinessAnalyst;
import storymagine.chat.coeur.domaine.agent.nextactreadiness.NextActReadinessAnalystInput;
import storymagine.chat.coeur.domaine.agent.nextactreadiness.NextActReadinessAnalystOutput;
import storymagine.chat.coeur.domaine.agent.npcmindstate.NpcMindStateAnalyst;
import storymagine.chat.coeur.domaine.agent.replyorigin.ReplyOriginAnalyst;
import storymagine.chat.coeur.domaine.agent.replyorigin.ReplyOriginAnalystInput;
import storymagine.chat.coeur.domaine.agent.replyorigin.ReplyOriginAnalystOutput;
import storymagine.chat.coeur.domaine.agent.npcmindstate.NpcMindStateAnalystInput;
import storymagine.chat.coeur.domaine.agent.npcmindstate.NpcMindStateAnalystOutput;
import storymagine.chat.coeur.domaine.agent.roleplaynarrator.RoleplayNarrator;
import storymagine.chat.coeur.domaine.agent.roleplaynarrator.RoleplayNarratorInput;
import storymagine.chat.coeur.domaine.agent.roleplaynarrator.RoleplayNarratorOutput;
import storymagine.chat.coeur.domaine.scenario.ChatScenario;
import storymagine.chat.coeur.domaine.scenario.ScenarioLanguage;
import storymagine.chat.coeur.domaine.scenario.Npc;
import storymagine.chat.coeur.domaine.scenario.NpcOpening;
import storymagine.chat.coeur.domaine.scenario.ScenarioStyle;
import storymagine.chat.coeur.domaine.session.StyleReceived;
import storymagine.chat.coeur.domaine.session.ChatContextBudget;
import storymagine.chat.coeur.domaine.session.ChatPromptBuilder;
import storymagine.chat.coeur.domaine.session.ChatPromptBuilder.ChatPrompt;
import storymagine.chat.coeur.domaine.session.ChatSession;
import storymagine.chat.coeur.domaine.session.ReplyTrace;
import storymagine.chat.coeur.domaine.session.ChatTurn;
import storymagine.chat.coeur.domaine.session.Compaction;
import storymagine.chat.coeur.domaine.session.PlayerMessage;
import storymagine.chat.coeur.domaine.session.SavePoint;
import storymagine.chat.coeur.domaine.session.Scene;
import storymagine.chat.coeur.domaine.session.SpeakerSelector;
import storymagine.chat.coeur.domaine.session.TurnNumber;
import storymagine.chat.coeur.ports.ChatStoragePort;
import storymagine.commun.coeur.ports.GenerationCancelledException;
import storymagine.commun.coeur.ports.LogPort;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Orchestrates one exchange : runs SpeakerSelector to pick which Cast member(s) answer the
 * player's line, calls RoleplayNarrator once per selected Npc in turn — each seeing the previous
 * one's reply, so a multi-Npc round reads as a real conversation, not parallel monologues — then
 * folds older turns into the summary once the live transcript outgrows its estimated token budget
 * (see ChatContextBudget). See RoleplayNarrator.md for the prompt design, ChatSummarizer.md for
 * the compaction rationale, and the multi-NPC plan (project memory / evols) for SpeakerSelector.
 */
public class ChatServiceImpl implements ChatService {

    /** Absolute floor of turns kept verbatim after a compaction (1 exchange), whatever the window
     *  size — see compactIfNeeded/keepTurnCount : the real amount is normally much higher, scaled
     *  to ChatContextBudget.keepTokensTarget, this is only the last-resort minimum. */
    private static final int MIN_KEEP_TURNS = 2;

    private final ChatStoragePort            storage;
    private final RoleplayNarrator           roleplayNarrator;
    private final ChatSummarizer             summarizer;
    private final NextActReadinessAnalyst    nextActReadinessAnalyst;
    private final NpcMindStateAnalyst        npcMindStateAnalyst;
    private final ReplyOriginAnalyst         replyOriginAnalyst;
    private final LogPort                    log;
    private final Random                     random;

    public ChatServiceImpl(ChatStoragePort storage, RoleplayNarrator roleplayNarrator, ChatSummarizer summarizer,
                            NextActReadinessAnalyst nextActReadinessAnalyst, NpcMindStateAnalyst npcMindStateAnalyst) {
        this(storage, roleplayNarrator, summarizer, nextActReadinessAnalyst, npcMindStateAnalyst, LogPort.NOOP);
    }

    public ChatServiceImpl(ChatStoragePort storage, RoleplayNarrator roleplayNarrator, ChatSummarizer summarizer,
                            NextActReadinessAnalyst nextActReadinessAnalyst, NpcMindStateAnalyst npcMindStateAnalyst,
                            LogPort log) {
        this(storage, roleplayNarrator, summarizer, nextActReadinessAnalyst, npcMindStateAnalyst, log, new Random());
    }

    /** random is a test seam (SpeakerSelector's no-mention fallback) — real wiring never needs to pass it explicitly. */
    public ChatServiceImpl(ChatStoragePort storage, RoleplayNarrator roleplayNarrator, ChatSummarizer summarizer,
                            NextActReadinessAnalyst nextActReadinessAnalyst, NpcMindStateAnalyst npcMindStateAnalyst,
                            LogPort log, Random random) {
        this(storage, roleplayNarrator, summarizer, nextActReadinessAnalyst, npcMindStateAnalyst, null, log, random);
    }

    /** replyOriginAnalyst may be null : the "where does this reply come from" debug button is then unavailable. */
    public ChatServiceImpl(ChatStoragePort storage, RoleplayNarrator roleplayNarrator, ChatSummarizer summarizer,
                            NextActReadinessAnalyst nextActReadinessAnalyst, NpcMindStateAnalyst npcMindStateAnalyst,
                            ReplyOriginAnalyst replyOriginAnalyst, LogPort log, Random random) {
        this.replyOriginAnalyst      = replyOriginAnalyst;
        this.storage                 = storage;
        this.roleplayNarrator        = roleplayNarrator;
        this.summarizer              = summarizer;
        this.nextActReadinessAnalyst = nextActReadinessAnalyst;
        this.npcMindStateAnalyst     = npcMindStateAnalyst;
        this.log                     = log;
        this.random                  = random;
    }

    @Override
    public List<String> listScenarios(Path chatScenariosRoot) {
        return storage.listScenarioNames(chatScenariosRoot);
    }

    @Override
    public ChatScenario loadScenario(Path chatScenariosRoot, String name) {
        return storage.loadScenario(chatScenariosRoot, name);
    }

    @Override
    public boolean hasSavedSession(Path chatScenariosRoot, ChatScenario scenario) {
        return storage.hasPlayedTurns(chatScenariosRoot, scenario);
    }

    @Override
    public boolean hasSavedSession(Path chatScenariosRoot, String scenarioName) {
        return storage.hasPlayedTurns(chatScenariosRoot, scenarioName);
    }

    @Override
    public boolean hasRun(Path chatScenariosRoot, String scenarioName) {
        return storage.hasRun(chatScenariosRoot, scenarioName);
    }

    @Override
    public void archiveRun(Path chatScenariosRoot, String scenarioName) {
        storage.resetSession(chatScenariosRoot, scenarioName);
    }

    @Override
    public ChatSession openSession(Path chatScenariosRoot, ChatScenario scenario, boolean reset) {
        if (reset) {
            storage.resetSession(chatScenariosRoot, scenario);
            // Loaded again AFTER the reset : a scenario with {pick ...} commands draws its paragraphs
            // for the new run, the instance received here holds the previous run's draws.
            return ChatSession.fresh(storage.loadScenario(chatScenariosRoot, scenario.name()));
        }
        return storage.loadSession(chatScenariosRoot, scenario);
    }

    @Override
    public ChatTurnResult sendMessage(Path chatScenariosRoot, ChatSession session, String rawPlayerInput) {
        return sendMessage(chatScenariosRoot, session, rawPlayerInput, ExchangeProgressListener.NOOP);
    }

    @Override
    public ChatTurnResult sendMessage(Path chatScenariosRoot, ChatSession session, String rawPlayerInput,
                                       ExchangeProgressListener listener) {
        PlayerMessage input = PlayerMessage.parse(rawPlayerInput);
        int playerTurnIndex = session.turns().size();
        // Un "DO:" vide au debut d'une histoire ou d'un acte ou l'auteur a ecrit {npc-starts} :
        // c'est un PNJ qui ouvre (voir NpcOpening), le calcul doit preceder l'ajout du tour joueur.
        NpcOpening opening = input.isEmptyHandoff() ? session.npcOpeningAt(playerTurnIndex) : NpcOpening.NONE;
        ChatTurn playerTurn = new ChatTurn(ChatTurn.Speaker.PLAYER, input.formattedLine());
        session.append(playerTurn);
        storage.saveSession(chatScenariosRoot, session); // un tour est ecrit des qu'il existe
        listener.onTurnReady(playerTurn);
        try {
            List<RoundSpeaker> speakers = resolveSpeakers(session, input.formattedLine(), opening);
            return generateRepliesAndFinish(chatScenariosRoot, session, playerTurn, speakers, 0, listener);
        } catch (GenerationCancelledException e) {
            // N'arrive que quand AUCUN PNJ n'a repondu ce tour (voir generateRepliesAndFinish : une
            // replique deja aboutie survit desormais a un stop). Retire donc le tour joueur en
            // attente : rien n'a ete montre cote serveur pour cet echange, le joueur doit pouvoir
            // corriger et renvoyer son message sans qu'un tour orphelin ne traine dans l'historique
            // (voir ChatWebServer.handleMessage). Le fichier du tour, deja ecrit, est supprime aussi.
            session.truncateFrom(playerTurnIndex);
            storage.saveSession(chatScenariosRoot, session);
            throw e;
        }
    }

    @Override
    public ChatTurnResult openScene(Path chatScenariosRoot, ChatSession session, ExchangeProgressListener listener) {
        NpcOpening opening = session.pendingNpcOpening();
        if (opening.isNone()) {
            throw new IllegalStateException("Aucun personnage n'a a ouvrir la scene.");
        }
        // The named Npc speaks alone (no interjection), exactly as for a DO opening, but nothing is said by the player.
        List<RoundSpeaker> speakers = resolveSpeakers(session, "", opening);
        return generateRepliesAndFinish(chatScenariosRoot, session, null, speakers, 0, listener);
    }

    @Override
    public ChatTurnResult continueScene(Path chatScenariosRoot, ChatSession session, ExchangeProgressListener listener) {
        if (session.turns().isEmpty()) {
            throw new IllegalStateException("Rien à continuer : personne n'a encore parlé.");
        }
        // No player line is appended, so the previous round is the one that ends the history.
        List<Npc> primary = SpeakerSelector.select(session.scenario().cast(), session.activity(), "",
            repliesBefore(session, session.turns().size()), random);
        List<RoundSpeaker> speakers = primary.stream().map(npc -> new RoundSpeaker(npc, false)).toList();
        return generateRepliesAndFinish(chatScenariosRoot, session, null, speakers, 0, listener);
    }

    /**
     * Regenerates every reply since the last player turn — a "round" can be more than one Npc now
     * (see SpeakerSelector), so this drops the whole trailing run of LLM/NARRATOR turns after that
     * player line, not just a single last turn. Re-runs SpeakerSelector fresh : a retry can pick a
     * different set of Npcs than the round it replaces (accepted simplification, see the multi-NPC
     * plan — tracking and forcing the exact same speakers back would need extra state for little
     * practical benefit).
     */
    @Override
    public ChatTurnResult retry(Path chatScenariosRoot, ChatSession session) {
        return retry(chatScenariosRoot, session, null);
    }

    /**
     * fromNpcId == null : regenerates the whole round, re-running SpeakerSelector fresh — a retry
     * can then pick a different set of Npcs than the round it replaces (accepted simplification,
     * see the multi-NPC plan). fromNpcId != null : keeps every reply strictly before that Npc's
     * turn in the current round untouched, and replays only that Npc and whichever ones originally
     * followed it — same identities, same primary/interjecting role, never re-selected (see
     * ChatService.retry(fromNpcId) javadoc for why a fresh selection would be wrong here).
     */
    @Override
    public ChatTurnResult retry(Path chatScenariosRoot, ChatSession session, String fromNpcId) {
        List<ChatTurn> turns = session.turns();
        int lastPlayerIdx = lastPlayerTurnIndex(turns);
        if (lastPlayerIdx < 0 || lastPlayerIdx == turns.size() - 1) {
            throw new IllegalStateException(
                "Rien à régénérer : le dernier tour n'est pas une réponse du personnage.");
        }
        ChatTurn playerTurn = turns.get(lastPlayerIdx);

        if (fromNpcId == null) {
            int replacedCount = turns.size() - (lastPlayerIdx + 1);
            // Calcule avant le rewind : un "DO:" vide d'ouverture doit retrouver son PNJ (voir NpcOpening).
            NpcOpening opening = PlayerMessage.parse(playerTurn.text()).isEmptyHandoff()
                ? session.npcOpeningAt(lastPlayerIdx) : NpcOpening.NONE;
            // retire tout ce qui suit ce tour joueur, le garde lui
            rewindTo(chatScenariosRoot, session, numberOfTurnAt(session, lastPlayerIdx));
            List<RoundSpeaker> speakers = resolveSpeakers(session, playerTurn.text(), opening);
            return generateRepliesAndFinish(chatScenariosRoot, session, playerTurn, speakers, replacedCount,
                ExchangeProgressListener.NOOP);
        }

        List<RoundSpeaker> toRegenerate = new ArrayList<>();
        int fromIdx = -1;
        boolean sawPrimary = false;
        for (int i = lastPlayerIdx + 1; i < turns.size(); i++) {
            ChatTurn t = turns.get(i);
            if (t.speaker() != ChatTurn.Speaker.LLM) continue;
            boolean isPrimary = !sawPrimary;
            sawPrimary = true;
            if (fromIdx < 0 && fromNpcId.equals(t.npcId())) fromIdx = i;
            if (fromIdx >= 0) {
                Npc npc = session.scenario().cast().find(t.npcId())
                    .orElseThrow(() -> new IllegalStateException("PNJ inconnu : " + t.npcId()));
                toRegenerate.add(new RoundSpeaker(npc, !isPrimary));
            }
        }
        if (fromIdx < 0) {
            throw new IllegalStateException("Ce PNJ n'a pas répondu dans ce tour.");
        }
        int replacedCount = turns.size() - fromIdx;
        rewindTo(chatScenariosRoot, session, numberOfTurnAt(session, fromIdx - 1));
        return generateRepliesAndFinish(chatScenariosRoot, session, playerTurn, toRegenerate, replacedCount,
            ExchangeProgressListener.NOOP);
    }

    private static int lastPlayerTurnIndex(List<ChatTurn> turns) {
        for (int i = turns.size() - 1; i >= 0; i--) {
            if (turns.get(i).speaker() == ChatTurn.Speaker.PLAYER) return i;
        }
        return -1;
    }

    @Override
    public int undo(Path chatScenariosRoot, ChatSession session, int steps) {
        List<ChatTurn> turns = session.turns();
        int targetIdx = -1;
        int remaining = Math.max(1, steps);
        for (int i = turns.size() - 1; i >= 0; i--) {
            if (turns.get(i).speaker() == ChatTurn.Speaker.PLAYER) {
                targetIdx = i;
                if (--remaining == 0) break;
            }
        }
        if (targetIdx < 0) return 0;
        int removedCount = turns.size() - targetIdx;
        rewindTo(chatScenariosRoot, session, numberOfTurnAt(session, targetIdx - 1));
        storage.saveSession(chatScenariosRoot, session);
        return removedCount;
    }

    @Override
    public int rollbackTo(Path chatScenariosRoot, ChatSession session, TurnNumber to) {
        TurnNumber last = session.lastTurnNumber();
        if (to.compareTo(last) > 0) {
            throw new IllegalArgumentException("Tour #" + to.value() + " inexistant : le dernier tour est #" + last.value());
        }
        int removed = last.value() - to.value();
        if (removed == 0) return 0;
        rewindTo(chatScenariosRoot, session, to);
        try {
            compactIfNeeded(chatScenariosRoot, session);
        } catch (GenerationCancelledException e) {
            clearInterruptFlag(); // meme traitement qu'un resume vide : retente au prochain tour
        }
        storage.saveSession(chatScenariosRoot, session);
        return removed;
    }

    /**
     * The destructive core of every rollback (rollbackTo, undo, retry) : the state just after turn
     * `to` is rebuilt from the persisted run (see ChatStoragePort.loadSessionAt — the right
     * compaction, the verbatim turns after it, the act that turn was written in), everything after
     * it is deleted from disk, and the session's conversation is replaced in place. Presence and
     * interjection settings are the player's own and stay as they are.
     */
    private void rewindTo(Path chatScenariosRoot, ChatSession session, TurnNumber to) {
        ChatSession atTurn = storage.loadSessionAt(chatScenariosRoot, session.scenario(), to);
        storage.truncateAfter(chatScenariosRoot, session.scenario(), to);
        session.restoreConversationFrom(atTurn);
    }

    /** The TurnNumber of the window's turn at index (index -1 is the turn just before the window). */
    private static TurnNumber numberOfTurnAt(ChatSession session, int index) {
        return TurnNumber.of(session.firstTurnNumber().value() + index);
    }

    /**
     * Shared tail of sendMessage/retry : session already has the player's turn appended (and
     * nothing after it). Calls RoleplayNarrator once per speaker, in order — each call reads
     * session.turns() fresh, so speaker 2+ sees speaker 1's reply already in the transcript, not
     * just the player's line. Only a non-interjecting (primary) speaker's [NEXT ACT] trigger is ever
     * honoured — an interjector reacts in one aside, never addressed by the player, and was never
     * meant to have the authority to end a scene (see evols 2026-08-02) ; the marker is still
     * stripped from their reply either way (see RoleplayNarrator), it just has no effect on the act.
     * A trigger is only noted : the act advances ONCE, after the whole round (also after an early
     * end by Stop), so the speakers after the one who triggered it still answer in the scene the
     * player was in, and the new scene's opening narration closes the round. Advancing mid-round
     * made the next speaker play in a scene nobody had set up.
     * replacedTurnCount is threaded straight into the result — see ChatTurnResult.
     * A speaker's presence is re-checked right before their own turn (not just once when the round
     * was planned) : the player can mute an Npc mid-round (see ChatWebServer's /cycle-activity, not
     * gated behind generation in progress) while an earlier speaker in the same round is still being
     * generated — without this check, that now-muted Npc would still speak, having already been
     * queued before the mute happened.
     *
     * Stop (see GenerationCancelledException) only ever throws out of here when NO speaker has
     * replied yet this round — sendMessage/retry then roll back whatever they'd already committed
     * (the player's turn, for sendMessage). Once at least one speaker HAS replied, a later
     * cancellation (a slower 2nd+ speaker, or the background compaction call below, which only ever
     * runs after every speaker already succeeded) just ends the round early instead of discarding
     * work the player already saw finish : whatever's in replyTurns survives, gets saved, and is
     * returned as a normal (shorter than requested) result — no exception, nothing for the caller to
     * unwind. A stray compaction cancellation is treated exactly like ChatSummarizer returning a
     * blank summary (see compactIfNeeded) : skipped this turn, retried whenever the next turn's
     * budget check trips again.
     */
    /** One speaker's turn in a round : npc plus whether they're reacting unprompted (see SpeakerSelector). */
    private record RoundSpeaker(Npc npc, boolean interjecting) {}

    private ChatTurnResult generateRepliesAndFinish(Path chatScenariosRoot, ChatSession session, ChatTurn playerTurn,
                                                      List<RoundSpeaker> speakers, int replacedTurnCount,
                                                      ExchangeProgressListener listener) {
        List<ChatTurn> replyTurns = new ArrayList<>();
        boolean actAdvanced = false;
        boolean nextActTriggered = false;
        List<ChatTurn> narratorTurnsFromAdvance = List.of();

        for (RoundSpeaker round : speakers) {
            String npcId = round.npc().id();
            if (!session.presentNpcIds().contains(npcId)) continue; // mute en cours de round, voir javadoc
            Scene scene = sceneFor(session, round.npc(), round.interjecting());
            RoleplayNarratorOutput reply;
            try {
                ScenarioStyle styleForThisReply = session.scenario().styleAt(session.currentAct()).drawn(random::nextDouble);
                session.rememberStyleReceived(new StyleReceived(round.npc().label(), styleForThisReply.text()));
                ChatScenario forThisReply = session.scenario().withStyle(styleForThisReply);
                reply = roleplayNarrator.call(new RoleplayNarratorInput(
                    forThisReply, scene, session.currentAct(), session.summary(),
                    turnsSeenBy(session, npcId, playerTurn != null),
                    session.generationSettings()), partial -> listener.onPartialReply(npcId, partial));
            } catch (GenerationCancelledException e) {
                if (replyTurns.isEmpty()) throw e; // rien produit ce tour : voir javadoc, sendMessage/retry annulent
                clearInterruptFlag(); // sinon les ecritures encore a venir (sauvegarde, reponse HTTP) echouent aussi
                break; // au moins une replique a deja abouti : on s'arrete la, elle est gardee (voir javadoc)
            }

            ChatTurn replyTurn = new ChatTurn(ChatTurn.Speaker.LLM, reply.replyText(), reply.thinking(), npcId);
            session.append(replyTurn);
            if (reply.prompt() != null) {
                session.rememberReplyTrace(new ReplyTrace(npcId, reply.prompt().system(), reply.prompt().user(),
                    reply.replyText(), reply.thinking()));
            }
            storage.saveSession(chatScenariosRoot, session); // un tour est ecrit des qu'il existe
            replyTurns.add(replyTurn);
            listener.onTurnReady(replyTurn);

            // Noted only : the scene changes once the whole round is played (see the javadoc above).
            if (reply.triggeredNextAct() && !round.interjecting()) nextActTriggered = true;
        }

        if (nextActTriggered) {
            int sizeBeforeAdvance = session.turns().size();
            actAdvanced = session.advanceAct();
            if (actAdvanced) {
                narratorTurnsFromAdvance = session.turns().subList(sizeBeforeAdvance, session.turns().size());
                for (ChatTurn narratorTurn : narratorTurnsFromAdvance) listener.onTurnReady(narratorTurn);
            }
        }

        boolean compacted;
        try {
            compacted = compactIfNeeded(chatScenariosRoot, session);
        } catch (GenerationCancelledException e) {
            clearInterruptFlag(); // meme raison que ci-dessus
            compacted = false; // voir javadoc : traite comme un resume vide, jamais comme un echec du round
        }
        storage.saveSession(chatScenariosRoot, session);
        return new ChatTurnResult(playerTurn, List.copyOf(replyTurns), compacted, currentPromptEstimate(session),
            actAdvanced, narratorTurnsFromAdvance, replacedTurnCount);
    }

    /**
     * A appeler juste apres avoir attrape et absorbe un GenerationCancelledException (round garde,
     * pas relance a l'appelant) — /stop a interrompu ce thread (voir ChatWebServer.handleStop) et
     * le flag reste positionne tant que rien ne le consomme. storage.saveSession et l'ecriture de
     * la reponse HTTP qui suivent sont adosses a des flux/canaux qui peuvent eux-memes echouer si le
     * thread est encore marque interrompu a ce moment-la (constate en pratique, voir evols) — d'ou
     * ce nettoyage systematique avant de continuer.
     */
    private static void clearInterruptFlag() {
        Thread.interrupted();
    }

    /**
     * Combines SpeakerSelector's mention/continuation/fallback pick with the independent
     * interjection rolls (see SpeakerSelector.rollInterjectors) into one ordered round : primary
     * speaker(s) first, interjectors after — an interjector's prompt sees the primary's reply
     * already in the transcript, matching the "react to what was just said" framing in
     * INTERJECTION_RULE.
     */
    /**
     * The turns an Npc reads. For a character whose DO mode is on, the player's line of this exchange
     * is shown with the "DO: " prefix, so the prompt's existing rule applies (the narrator's pen is
     * handed over for this reply : the character may then advance the scene and act for others,
     * including the player's character). The player's text on screen and in the history is untouched.
     * Nothing changes without a player line this round (the Continue button, an opening), for an
     * out-of-game "OOC:" line, or for a line the player already wrote as a "DO:".
     */
    private static List<ChatTurn> turnsSeenBy(ChatSession session, String npcId, boolean playerSpokeThisRound) {
        List<ChatTurn> turns = session.turns();
        if (!playerSpokeThisRound || !session.npcIdsInMode(NpcMode.DO).contains(npcId)) return turns;
        for (int i = turns.size() - 1; i >= 0; i--) {
            ChatTurn turn = turns.get(i);
            if (turn.speaker() != ChatTurn.Speaker.PLAYER) continue;
            PlayerMessage message = PlayerMessage.parse(turn.text());
            boolean ooc = turn.text().stripLeading().regionMatches(true, 0, "OOC:", 0, 4);
            if (message.mode() == PlayerMessage.Mode.NARRATOR_HANDOFF || ooc) return turns;
            List<ChatTurn> seen = new ArrayList<>(turns);
            seen.set(i, new ChatTurn(turn.speaker(), "DO: " + turn.text(), turn.thinking(), turn.npcId()));
            return seen;
        }
        return turns;
    }

    private List<RoundSpeaker> resolveSpeakers(ChatSession session, String playerMessage, NpcOpening opening) {
        if (!opening.isNone()) {
            // Ouverture voulue par l'auteur : ces PNJ seuls, dans l'ordre ecrit, sans interjection (voir NpcOpening).
            return SpeakerSelector.openingSpeakers(session.scenario().cast(), session.presentNpcIds(), opening, random).stream()
                .map(npc -> new RoundSpeaker(npc, false))
                .toList();
        }
        CastActivity activity = session.activity();
        List<Npc> primary = SpeakerSelector.select(session.scenario().cast(), activity, playerMessage,
            previousRoundReplies(session), random);
        List<Npc> interjectors = SpeakerSelector.rollInterjectors(session.scenario().cast(), activity, primary,
            interjectionChance(session), random);

        List<RoundSpeaker> round = new ArrayList<>();
        for (Npc npc : primary) round.add(new RoundSpeaker(npc, false));
        for (Npc npc : interjectors) round.add(new RoundSpeaker(npc, true));
        return round;
    }

    /**
     * The Npc replies of the round just before the player's line that was just appended, in the order
     * they were said (empty on the very first exchange) — used by SpeakerSelector.select to find who
     * was mentioned and who spoke alone. Scans backward from just before the last (current) player
     * turn, stopping at the previous player turn (a round's boundary) ; NARRATOR turns (act-advance
     * beats) are skipped without stopping the scan, since they can sit between an Npc's reply and the
     * next player turn within the same round.
     */
    private static List<ChatTurn> previousRoundReplies(ChatSession session) {
        return repliesBefore(session, session.turns().size() - 1);
    }

    /** The Npc replies that end the history before index endExclusive, back to the previous player turn. */
    private static List<ChatTurn> repliesBefore(ChatSession session, int endExclusive) {
        List<ChatTurn> turns = session.turns();
        List<ChatTurn> replies = new ArrayList<>();
        for (int i = endExclusive - 1; i >= 0; i--) {
            ChatTurn t = turns.get(i);
            if (t.speaker() == ChatTurn.Speaker.PLAYER) break;
            if (t.speaker() == ChatTurn.Speaker.LLM && t.npcId() != null) replies.add(0, t);
        }
        return replies;
    }

    private static double interjectionChance(ChatSession session) {
        Double configured = session.generationSettings().interjectionChance();
        return configured != null ? configured : RoleplayNarrator.INTERJECTION_CHANCE_DEFAULT;
    }

    /**
     * speaker gets every other present Npc (minus themselves) as otherPresent, and every present
     * cast member as absentTeammates — see Scene, ChatPromptBuilder.
     */
    private static Scene sceneFor(ChatSession session, Npc speaker, boolean interjecting) {
        var present = session.presentNpcIds();
        List<Npc> otherPresent = session.scenario().cast().npcs().stream()
            .filter(n -> present.contains(n.id()) && !n.id().equals(speaker.id()))
            .toList();
        var outside = session.outsideNpcIds();
        List<Npc> absentTeammates = session.scenario().cast().npcs().stream()
            .filter(n -> !present.contains(n.id()) && !outside.contains(n.id()))
            .toList();
        return new Scene(speaker, otherPresent, absentTeammates, interjecting);
    }

    /** The first present Npc, standing in for "who's speaking" when only a prompt SIZE estimate is needed. */
    private static Scene representativeScene(ChatSession session) {
        List<Npc> present = session.scenario().cast().npcs().stream()
            .filter(n -> session.presentNpcIds().contains(n.id()))
            .toList();
        if (present.isEmpty()) {
            throw new IllegalStateException("Aucun personnage present dans ce scenario.");
        }
        var outside = session.outsideNpcIds();
        List<Npc> absentTeammates = session.scenario().cast().npcs().stream()
            .filter(n -> !session.presentNpcIds().contains(n.id()) && !outside.contains(n.id()))
            .toList();
        return new Scene(present.get(0), present.subList(1, present.size()), absentTeammates, false);
    }

    /**
     * Estimated size (chars/4, see ChatContextBudget) of the prompt the NEXT turn would send,
     * computed locally from the session's state right now — after this turn's append and any
     * compaction — so the gauge reflects reality immediately instead of the size Ollama measured
     * for the call that just happened, which predates this turn's two new turns and any fold-in.
     */
    private int currentPromptEstimate(ChatSession session) {
        ChatPrompt next = ChatPromptBuilder.build(session.scenario(), representativeScene(session),
            session.currentAct(), session.summary(), session.turns());
        return ChatContextBudget.estimateTokens(next.system() + next.user());
    }

    /**
     * Estimated size of everything BUT the raw turns — character sheet, scenario, current act,
     * summary, formatting rules — built with an empty turn list so "Recent exchange:" is omitted
     * (see ChatPromptBuilder). Used to size the turns-only compaction budget dynamically instead of
     * a flat fraction, so a big character sheet, a long act or a growing summary make it compact
     * sooner rather than silently pushing the total prompt past the context window.
     */
    private int fixedPartsEstimate(ChatSession session) {
        ChatPrompt withoutTurns = ChatPromptBuilder.build(session.scenario(), representativeScene(session),
            session.currentAct(), session.summary(), List.of());
        return ChatContextBudget.estimateTokens(withoutTurns.system() + withoutTurns.user());
    }

    @Override
    public boolean advanceAct(Path chatScenariosRoot, ChatSession session) {
        boolean advanced = session.advanceAct();
        if (advanced) storage.saveSession(chatScenariosRoot, session);
        return advanced;
    }

    @Override
    public boolean previousAct(Path chatScenariosRoot, ChatSession session) {
        boolean movedBack = session.previousAct();
        if (movedBack) storage.saveSession(chatScenariosRoot, session);
        return movedBack;
    }

    @Override
    public NextActReadinessAnalystOutput analyzeNextActReadiness(Path chatScenariosRoot, ChatSession session) {
        int currentAct = session.currentAct();
        if (currentAct <= 0 || currentAct >= session.scenario().acts().size()) {
            throw new IllegalStateException("Pas d'acte suivant à analyser.");
        }
        return nextActReadinessAnalyst.call(new NextActReadinessAnalystInput(
            session.scenario(), representativeScene(session).speaker(), currentAct, session.summary(),
            session.turns(), session.generationSettings()));
    }

    @Override
    public NpcMindStateAnalystOutput analyzeMindState(Path chatScenariosRoot, ChatSession session, String npcId) {
        if (!session.presentNpcIds().contains(npcId)) {
            throw new IllegalStateException("PNJ absent de la scene : " + npcId);
        }
        Npc npc = session.scenario().cast().find(npcId)
            .orElseThrow(() -> new IllegalStateException("PNJ inconnu : " + npcId));
        return npcMindStateAnalyst.call(new NpcMindStateAnalystInput(
            session.scenario(), npc, session.currentAct(), session.summary(),
            session.turns(), session.generationSettings()));
    }

    @Override
    public ReplyOriginAnalystOutput analyzeLastReplyOrigin(Path chatScenariosRoot, ChatSession session) {
        if (replyOriginAnalyst == null) {
            throw new IllegalStateException("Analyse de l'origine d'une reponse non disponible.");
        }
        ReplyTrace trace = session.lastReplyTrace().orElseThrow(() -> new IllegalStateException(
            "Aucune reponse recente a analyser (partie rechargee, ou derniere reponse annulee)."));
        return replyOriginAnalyst.call(new ReplyOriginAnalystInput(session.scenario(), trace, session.generationSettings()));
    }

    @Override
    public SavePoint save(Path chatScenariosRoot, ChatSession session) {
        storage.saveSession(chatScenariosRoot, session); // le zip prend la partie telle qu'elle est sur disque
        return storage.createSavePoint(chatScenariosRoot, session);
    }

    @Override
    public List<SavePoint> listSavePoints(Path chatScenariosRoot, ChatScenario scenario) {
        return storage.listSavePoints(chatScenariosRoot, scenario);
    }

    @Override
    public void loadSavePoint(Path chatScenariosRoot, ChatSession session, String saveId) {
        // Pas de sauvegarde de securite automatique ici : elle surprenait plus qu'elle ne
        // rassurait (une entree apparaissait dans la liste sans explication). Le client demande
        // confirmation avant d'appeler ce point d'entree (voir chat.html) — l'ecrasement est donc
        // toujours un choix explicite du joueur, pas un accident a rattraper.
        ChatSession loaded = storage.loadSavePoint(chatScenariosRoot, session.scenario(), saveId);
        session.reloadScenario(loaded.scenario()); // the save's own {pick ...} draws
        session.restoreFrom(loaded);
        storage.saveSession(chatScenariosRoot, session);
    }

    @Override
    public void deleteSavePoint(Path chatScenariosRoot, ChatScenario scenario, String saveId) {
        storage.deleteSavePoint(chatScenariosRoot, scenario, saveId);
    }

    @Override
    public boolean cycleNpcActivity(Path chatScenariosRoot, ChatSession session, String npcId) {
        boolean changed = session.cycleActivity(npcId);
        if (changed) storage.saveSession(chatScenariosRoot, session);
        return changed;
    }

    @Override
    public void changeLanguage(Path chatScenariosRoot, ChatSession session, ScenarioLanguage language) {
        session.chooseLanguage(language);
        storage.saveSession(chatScenariosRoot, session);
    }

    @Override
    public void reloadScenario(Path chatScenariosRoot, ChatSession session) {
        ChatScenario fresh = storage.loadScenario(chatScenariosRoot, session.scenario().name());
        session.reloadScenario(fresh);
        storage.saveSession(chatScenariosRoot, session);
    }

    /**
     * Re-reads the scenario/cast from disk first (like reloadScenario) instead of reusing whatever
     * session.scenario() already held in memory — a restart is meant to be a true fresh start, so
     * it must pick up any edit made to scenario.txt or a character's .txt file since the session
     * was opened, not just wipe the conversation while replaying a stale in-memory scenario.
     */
    @Override
    public void restartSession(Path chatScenariosRoot, ChatSession session) {
        // Validate FIRST, before anything is archived or deleted : a scenario with an error must leave
        // the run in progress exactly as it is (the reset below clears current/ before the load).
        ScenarioReport report = storage.validateScenario(chatScenariosRoot, session.scenario().name());
        if (report.hasErrors()) throw new ScenarioValidationException(report);
        // Reset BEFORE loading : the load of a new run is what draws its {pick ...} paragraphs.
        storage.resetSession(chatScenariosRoot, session.scenario());
        ChatScenario freshScenario = storage.loadScenario(chatScenariosRoot, session.scenario().name());
        session.reloadScenario(freshScenario);
        ChatSession fresh = ChatSession.fresh(freshScenario);
        session.restore(fresh.summary(), fresh.turns(), fresh.currentAct(), fresh.forcedActivities());
        storage.saveSession(chatScenariosRoot, session);
    }

    @Override
    public PickDraws pickDraws(Path chatScenariosRoot, ChatSession session) {
        return storage.pickDraws(chatScenariosRoot, session.scenario());
    }

    @Override
    public List<String> scenarioWarnings(ChatScenario scenario) {
        return ScenarioValidator.checkScenario(scenario).warnings().stream().map(ScenarioIssue::display).toList();
    }

    /**
     * The warnings the 🐞 view shows : without the style.txt ones (its length), since with {N%} lines the
     * file is not what a character receives — the view shows the drawn style instead.
     */
    private List<String> warningsForDebugView(ChatScenario scenario) {
        return ScenarioValidator.checkScenario(scenario).warnings().stream()
            .filter(issue -> !ScenarioValidator.STYLE_FILE.equals(issue.where()))
            .map(ScenarioIssue::display)
            .toList();
    }

    @Override
    public ScenarioPromptView scenarioPrompt(ChatSession session) {
        ChatScenario scenario = session.scenario();
        int currentAct = session.currentAct();
        boolean actActive = currentAct > 0 && currentAct <= scenario.acts().size();
        return new ScenarioPromptView(scenario.premise(), currentAct, scenario.acts().size(),
            actActive ? scenario.acts().get(currentAct - 1).text() : "", scenario.styleAt(currentAct).text(),
            session.lastStyleReceived().orElse(null), warningsForDebugView(scenario));
    }

    @Override
    public int contextWindow() {
        return roleplayNarrator.contextWindow();
    }

    private boolean compactIfNeeded(Path chatScenariosRoot, ChatSession session) {
        List<ChatTurn> turns = session.turns();
        if (turns.size() <= MIN_KEEP_TURNS) return false;

        int threshold = ChatContextBudget.turnsBudget(roleplayNarrator.contextWindow(), fixedPartsEstimate(session));
        String playerName = session.scenario().playerName();
        int turnsTokens = ChatContextBudget.estimateTokens(
            ChatPromptBuilder.transcript(turns, session.scenario().cast(), playerName));
        if (turnsTokens <= threshold) return false;

        int keepCount = keepTurnCount(turns.size(), turnsTokens, threshold);
        List<ChatTurn> toFold = turns.subList(0, turns.size() - keepCount);
        List<ChatTurn> toKeep = turns.subList(turns.size() - keepCount, turns.size());

        String newSummary = summarizer.call(new ChatSummarizerInput(session.summary(),
            ChatPromptBuilder.transcript(toFold, session.scenario().cast(), playerName),
            session.scenario().language())).summary();
        if (newSummary == null || newSummary.isBlank()) {
            log.warn("ChatSummarizer a renvoyé un résumé vide — compactage ignoré ce tour-ci, historique conservé");
            return false;
        }
        // Les tours replies ne sont pas supprimes du disque : ils restent dans la suite des tours, la
        // compaction n'est qu'un fichier de plus (voir ChatStoragePort.writeCompaction).
        Compaction compaction = session.compactInto(newSummary, toKeep);
        storage.writeCompaction(chatScenariosRoot, session.scenario(), compaction);
        return true;
    }

    /**
     * How many of the most recent turns survive a compaction, raw — approximated from the average
     * turn size observed in this window (turnsTokens / turnCount) rather than an exact per-turn
     * accounting pass, same "rough estimate" spirit as ChatContextBudget itself : that average
     * converts ChatContextBudget.keepTokensTarget's token budget back into a turn count. Always at
     * least MIN_KEEP_TURNS, and always less than turnCount — a compaction that folds nothing would
     * defeat its own purpose (and busy-loop retrying every subsequent turn).
     */
    private int keepTurnCount(int turnCount, int turnsTokens, int threshold) {
        int avgTurnTokens = Math.max(1, turnsTokens / turnCount);
        int keepTarget = ChatContextBudget.keepTokensTarget(roleplayNarrator.contextWindow(), threshold);
        int keepCount = Math.max(MIN_KEEP_TURNS, keepTarget / avgTurnTokens);
        return Math.min(keepCount, turnCount - 1);
    }

}
