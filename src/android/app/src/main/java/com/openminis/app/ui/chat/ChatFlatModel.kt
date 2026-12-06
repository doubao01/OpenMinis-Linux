package com.openminis.app.ui.chat

// [T-android-round-collapse] Round model — extracted from ChatFlatItems.kt so
// the flat-items builder stays under the architecture policy line cap. The
// model is intentionally dumb (no Compose imports): ChatRound/ProcessSegment
// describe rounds and their folded process segments, RoundSplit is the
// immutable split result the builder walks.


// ── [T-android-round-collapse] Round model ──────────────────────────────
//
// A round = one user message + every assistant/system message after it up to
// the next user message. The fold unit is the ROUND, not the assistant
// message: the user's mental model is "我问一句 → AI 干活 → 回复", so a
// resume continuation or a group-chat reply that lands inside the same round
// must not sprout its own fold bar — one round, one bar, round-wide totals.
//
// Fold rules (taixu RoundCollapse projection + OmniBot one-expression state):
//  1. a process RUN of ≤ 2 steps → never cards (a bar summarising two rows is
//     noise) — the round-wide foldable count was replaced by the per-run
//     SEGMENT_MIN_STEPS threshold in the [P-process-card] rework;
//  2. a RUNNING round is always fully open — effectiveExpanded =
//     isRunning || expanded — so completion auto-collapses with no trigger
//     of its own: the round simply stops forcing itself open;
//  3. a collapsed round keeps its LATEST 2 steps visible (the "刚才在干什
//     么" tail) and folds the rest into the summary bar;
//  4. the bar is emitted after its run's last block — visually below the
//     round's reply under reverseLayout (T-android-fold-bar-order). Its key is
//     `"<round anchor>--<first step>"`, and the anchor is round-STABLE (see
//     [ChatRound.key]) — a running round that gains another assistant message
//     must not re-key the card the user is looking at.
private class ChatRound(
    /**
     * [P-process-card-dup] The round's STABLE anchor id — its first user
     * message, falling back to its first assistant message and only then to
     * its last one. This used to be `messages[lastAssistantIdx].id`, which
     * moves mid-round: the frozen-prefix build (see the
     * [T-android-stream-pipeline-incremental] caller) sees the round WITHOUT
     * the streaming message, so its last assistant is an earlier row than the
     * one the live build sees. Same run, two different `round.key`s → the card
     * row the frozen side emitted and the one the live side emits no longer
     * collide, so a resumed run rendered TWO process cards, and every collapse
     * / auto-expand record keyed on the vanished id was lost (spinner stuck on
     * ✅, manual collapse forgotten). Keyed on the anchor keeps both builds
     * naming the same card.
     */
    val key: String,
    val lastAssistantIdx: Int,
    val isRunning: Boolean,
    val thinkingCount: Int,
    val toolCount: Int,
    val hasFailure: Boolean,
    val totalMs: Long,
    /**
     * [P-process-card] Contiguous process runs inside the round, split by
     * visible reply text. One card per run (the reference layout: a capsule
     * "已调用 N 个工具" between paragraphs), not one bar per round. The bar
     * is emitted after the run's last block, so under reverseLayout it sits
     * visually ABOVE the reply that follows it.
     */
    val segments: List<ProcessSegment>,
)

/**
 * One stretch of process blocks between reply texts. [lastBlockId] is the
 * block the card is emitted after; [firstBlockId] anchors the expanded
 * card's step rows so they render inside the card instead of in the list.
 */
private class ProcessSegment(
    val lastMessageIdx: Int,
    val firstBlockId: String,
    val lastBlockId: String,
    val blockIds: Set<String>,
    val thinkingCount: Int,
    val toolCount: Int,
    val hasFailure: Boolean,
    val totalMs: Long,
    val steps: List<ProcessStepRef>,
    val running: Boolean,
    /**
     * [P-process-card] What the card is doing right now, for the live header:
     * "thinking" while reasoning streams, "tool" while a tool runs, "" once
     * the run has settled. "输出中" was dropped — reply text ends the card
     * immediately, so that state would flash for a single frame.
     */
    val activity: String,
    /** Title of the tool currently running, empty otherwise. */
    val activityTitle: String,
    /** Start of the run's earliest still-open step; the card ticks from it. */
    val startedAtMs: Long,
    /**
     * [P-process-card-dup] True when this run's last block sits exactly at the
     * frozen/live boundary, i.e. its card row is owned by the LIVE build and
     * must not be emitted here. See the [buildFlatChatItems]
     * `processCardBoundary` parameter — that single rule is what keeps the two
     * builds from each emitting the card.
     */
    val deferredCard: Boolean = false,
)

/**
 * One row of an expanded process card: a thinking block or a tool block,
 * in the order it happened. Pure data — the composable decides icons.
 */
internal data class ProcessStepRef(
    val id: String,
    val kind: String,
    val title: String,
    val status: ToolBlockStatus?,
    val durationMs: Long,
    val running: Boolean,
    /**
     * [P-process-card] The block itself. The expanded card renders steps
     * with the SAME components as the unfolded list — ThinkingBlock for
     * reasoning, ToolCallPill for tool calls — so icons, colors, duration
     * chips and status styling stay in sync by construction instead of by
     * imitation. The flat fields above stay for the header's counts and
     * tests.
     */
    val block: AssistantBlock,
)

/** A process run shorter than this stays inline (a card for one row is noise). */
private const val SEGMENT_MIN_STEPS = 2

/**
 * [message]'s blocks after the speaker / sub-agent visibility filters.
 * Shared by the round pre-pass and the row loop so the summary bar's counts
 * can never drift from what the rows actually render.
 */
private fun effectiveBlocks(message: ChatMessage, activeSubAgentToolIds: Set<String>): List<AssistantBlock> {
    // Finished group utterances drop their tool cards. A live speaker still
    // shows the current thinking block or tool card.
    val hideSpeakerTools = !message.speakerName.isNullOrBlank() &&
        !message.isStreaming && !message.isAwaitingModelResponse
    if (!hideSpeakerTools && activeSubAgentToolIds.isEmpty()) return message.toolBlocks
    // A sub-agent transcript card is hidden only while its run is still
    // live in the top bar — the bar and the card would otherwise show the
    // same run twice. Once the run finishes the bar drops it, so the card
    // must come back here: with the old "hide whenever the bar is on" rule a
    // completed sub-agent left no trace anywhere on the session page.
    fun hiddenSubAgent(block: AssistantBlock): Boolean =
        isSubAgentTranscriptCard(block) &&
            (block.id in activeSubAgentToolIds || block.id.substringBefore("#sub-") in activeSubAgentToolIds)
    return message.toolBlocks.filterNot { block ->
        hiddenSubAgent(block) || (hideSpeakerTools && block.kind == "tool_use")
    }
}

private class RoundSplit(val rounds: List<ChatRound>, private val roundOfIdx: IntArray) {
    fun roundAt(idx: Int): ChatRound? = rounds.getOrNull(roundOfIdx[idx])
}

/**
 * Rounds are projected from [fromIndex]'s round onward: the frozen prefix
 * build needs every round, a live suffix build only its current one.
 * [processCardBoundary] marks the run crossing the split so exactly one side
 * emits its card (see [buildFlatChatItems]).
 */
private fun splitRounds(
    messages: List<ChatMessage>,
    activeSubAgentToolIds: Set<String>,
    processCardBoundary: Int = -1,
    // Live suffix builds only emit rows at/after fromIndex; re-folding every
    // earlier round per streaming tick was O(transcript) with no output.
    fromIndex: Int = 0,
): RoundSplit {
    val roundOfIdx = IntArray(messages.size) { -1 }
    val rounds = mutableListOf<ChatRound>()
    var start = if (fromIndex <= 0) 0 else {
        // Start of the round containing fromIndex - 1.
        var i = (fromIndex - 1).coerceAtMost(messages.lastIndex)
        while (i > 0 && messages[i].role != "user") i--
        i
    }
    var lastAssistantIdx = -1
    // [P-process-card-dup] Round anchor candidates, in stability order. The
    // round's user message (the LAST one, when the user fired several in a
    // row) is the only id that can never move while the round grows, so it
    // wins; a round that opens with assistant rows (a session whose first
    // turn is a resume, a leading system notice) falls back to its FIRST
    // assistant, which is equally stable because both the frozen and the live
    // build see it — the streamed message is never the first assistant of a
    // round that also has settled rows.
    var roundUserId: String? = null
    var roundFirstAssistantId: String? = null
    var running = false
    var thinkingCount = 0
    var toolCount = 0
    var hasFailure = false
    var totalMs = 0L
    val segments = mutableListOf<ProcessSegment>()
    // The open process run: blocks accumulated since the last reply text.
    // segLastMessageIdx is the message holding the run's LAST block — the
    // card is emitted there, which is not where the run started when a
    // resume continuation keeps adding steps in the next message.
    var segLastMessageIdx = -1
    var segFirstId = ""
    var segLastId = ""
    val segIds = mutableSetOf<String>()
    val segSteps = mutableListOf<ProcessStepRef>()
    var segThinking = 0
    var segTools = 0
    var segFailure = false
    var segMs = 0L
    var segRunning = false
    var segActivity = ""
    var segActivityTitle = ""
    var segStartedAt = 0L

    /**
     * [P-process-card] [closedByReplyText] says why the run ended. Its reply
     * text settles the card at once — a step still marked in flight is
     * history the moment the answer starts. A run the round closed instead
     * (next user turn, end of list) stays live while the round does, because
     * it can still take steps.
     */
    fun flushSegment(closedByReplyText: Boolean) {
        if (segSteps.size >= SEGMENT_MIN_STEPS) {
            val live = !closedByReplyText && (segRunning || running)
            segments.add(ProcessSegment(
                lastMessageIdx = segLastMessageIdx,
                firstBlockId = segFirstId,
                lastBlockId = segLastId,
                blockIds = segIds.toSet(),
                thinkingCount = segThinking,
                toolCount = segTools,
                hasFailure = segFailure,
                totalMs = segMs,
                steps = segSteps.toList(),
                running = live,
                activity = segActivity,
                activityTitle = segActivityTitle,
                startedAtMs = segStartedAt,
                // [P-process-card-dup] The run that ends exactly at the split
                // is the one the streamed message continues, so the two builds
                // must not BOTH emit its card row.
                deferredCard = processCardBoundary >= 0 && segLastMessageIdx == processCardBoundary - 1,
            ))
        }
        segLastMessageIdx = -1; segFirstId = ""; segLastId = ""
        segIds.clear(); segSteps.clear()
        segThinking = 0; segTools = 0; segFailure = false; segMs = 0L
        segRunning = false; segActivity = ""; segActivityTitle = ""; segStartedAt = 0L
    }

    fun closeRound(endExclusive: Int) {
        flushSegment(closedByReplyText = false)
        if (lastAssistantIdx < 0) return // no assistant payload: nothing to fold
        val round = ChatRound(
            // [P-process-card-dup] Stable anchor, never `lastAssistantIdx`.
            key = roundUserId ?: roundFirstAssistantId ?: messages[lastAssistantIdx].id,
            lastAssistantIdx = lastAssistantIdx, isRunning = running,
            thinkingCount = thinkingCount, toolCount = toolCount,
            hasFailure = hasFailure, totalMs = totalMs, segments = segments.toList(),
        )
        val roundIdx = rounds.size
        rounds.add(round)
        for (i in start until endExclusive) roundOfIdx[i] = roundIdx
    }

    fun resetRound(newStart: Int) {
        start = newStart
        lastAssistantIdx = -1
        roundUserId = null
        roundFirstAssistantId = null
        running = false
        thinkingCount = 0
        toolCount = 0
        hasFailure = false
        totalMs = 0L
        segments.clear()
    }

    for (idx in start until messages.size) {
        val raw = messages[idx]
        if (raw.role == "user") {
            closeRound(idx)
            resetRound(idx)
            roundUserId = raw.id
        }
        if (raw.role == "assistant") {
            if (roundFirstAssistantId == null) roundFirstAssistantId = raw.id
            lastAssistantIdx = idx
            if (raw.isStreaming || raw.isAwaitingModelResponse) running = true
            val blocks = effectiveBlocks(raw, activeSubAgentToolIds)
            for (block in blocks) {
                // [P-process-card] A tool that is still running IS part of
                // the process run. The old exclusion kept in-flight tools in
                // the list "so they stay visible", but the card is now the
                // only copy of a run: stepRunning already records the live
                // step and the row loop drops every id the segment owns.
                // Leaving RUNNING/PENDING/STREAMING out shrank a live run of
                // "thinking + the tool it just started" below SEGMENT_MIN_STEPS,
                // so the card never formed and the steps leaked back into the
                // list — the exact duplication the card exists to prevent.
                // ask_user_question stays out: it is a user-facing prompt,
                // not a process step, and must remain tappable while folded.
                val isProcess = block.kind == "thinking" ||
                    (block.kind == "tool_use" && !isAlwaysVisibleProcessTool(block))
                // Reply text (or an always-visible tool) ends the current
                // process run: the card summarises what happened BEFORE the
                // text, which is where the reference puts it.
                // [P-process-card] BLANK text is not reply text. Providers
                // routinely emit a bare "\n\n" before a tool call; restored
                // sessions turn that into a text block, and an
                // isNotEmpty() check here flushed the segment while it held
                // only the restored thinking block — below
                // SEGMENT_MIN_STEPS, so the thinking was dropped and every
                // card read "思考 0". Only text the user can actually read
                // closes a card.
                if (!isProcess && block.kind == "text" && block.content.isNotBlank()) {
                    flushSegment(closedByReplyText = true)
                }
                if (!isProcess) continue
                if (segSteps.isEmpty()) segFirstId = block.id
                segLastMessageIdx = idx
                segLastId = block.id
                segIds += block.id
                segMs += block.durationMs
                if (segStartedAt == 0L && block.startTimeMs > 0L) segStartedAt = block.startTimeMs
                val stepRunning = block.toolStatus in IN_FLIGHT_PROCESS_TOOL_STATUSES ||
                    (block.kind == "thinking" && raw.isStreaming && block.id == blocks.lastOrNull()?.id)
                if (stepRunning) {
                    segRunning = true
                    // Latest running step wins: the header reports what is
                    // happening NOW, not what happened first.
                    segActivity = if (block.kind == "thinking") "thinking" else "tool"
                    segActivityTitle = if (block.kind == "thinking") "" else displayToolTitle(block.toolName, block.toolArgs, block.toolTitle)
                }
                when (block.kind) {
                    "thinking" -> {
                        thinkingCount++
                        segThinking++
                        totalMs += block.durationMs
                    }
                    "tool_use" -> {
                        toolCount++
                        segTools++
                        totalMs += block.durationMs
                        if (block.toolStatus == ToolBlockStatus.FAILED) {
                            hasFailure = true
                            segFailure = true
                        }
                    }
                }
                segSteps += ProcessStepRef(
                    id = block.id,
                    kind = block.kind,
                    title = if (block.kind == "thinking") "" else displayToolTitle(block.toolName, block.toolArgs, block.toolTitle).ifEmpty { "tool" },
                    status = block.toolStatus,
                    durationMs = block.durationMs,
                    running = stepRunning,
                    block = block,
                )
            }
        }
    }
    closeRound(messages.size)
    return RoundSplit(rounds, roundOfIdx)
}
