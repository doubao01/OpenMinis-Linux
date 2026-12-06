package com.openminis.app.ui.chat

// [T-android-split-chat] Flat-chat-item data model + flatten/merge transforms
// extracted verbatim from ChatScreen.kt: FlatChatItem (sealed), mergeStreamingOverlay,
// buildFlatChatItems. Imports trimmed after ChatScreen.kt split; all internal.

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.key
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.tools.PresentTool

internal sealed class FlatChatItem {
    abstract val key: String
    abstract val contentType: String

    /**
     * Defensive-dedupe helper: the same row with `#<n>` appended to the key.
     * The suffix lives ONLY in the key — message ids and `messageId` fields
     * stay clean so key parsing (FlatKeys.parse) always recovers the real
     * id. Before this hook the dedupe rewrote UserBubble.message.id itself,
     * which is what desynced the up-button target resolution.
     */
    abstract fun withKeySuffix(suffix: String): FlatChatItem

    /**
     * Cheap-equals — see [AssistantMarkdownBlock]. User messages are short and
     * don't stream, but during a streaming overlay rebuild we still re-create
     * the entire FlatChatItem list, and LazyColumn calls equals to decide skip.
     * Compare by id + reference identity of the wrapped ChatMessage.
     */
    class UserBubble(
        val message: ChatMessage,
        private val keySuffix: String = "",
    ) : FlatChatItem() {
        override val key = FlatKeys.of(FlatKeys.KIND_USER, message.id) + keySuffix
        override val contentType = "user"
        override fun withKeySuffix(suffix: String): FlatChatItem = UserBubble(message, suffix)
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is UserBubble) return false
            // ChatMessage is a data class; reuse its equals (cheap for user
            // bubbles which carry short content and small attachment lists).
            return message == other.message
        }
        override fun hashCode(): Int = message.hashCode()
    }

    data class AssistantHeader(
        val messageId: String,
        val speakerName: String = "",
        val speakerVendor: String = "",
        private val keySuffix: String = "",
    ) : FlatChatItem() {
        override val key = FlatKeys.of(FlatKeys.KIND_HEADER, messageId) + keySuffix
        override val contentType = "header"
        override fun withKeySuffix(suffix: String): FlatChatItem = copy(keySuffix = suffix)
    }

    /**
     * One rendered markdown sub-block (paragraph, code block, list, …) of an
     * assistant reply. Pattern A from the streaming-markdown research: each
     * block is its own LazyColumn item so completed blocks are frozen by
     * LazyList's per-item anchor and only the trailing "live" block
     * re-parses on every chunk. Replaces the previous "whole assistant text
     * block is a single LazyColumn item containing an internal Column of
     * blocks" design which caused the user's scroll position to drift
     * mid-stream.
     *
     * Hand-rolled equals. Historical profile #3 was a full char-by-char
     * compare of `messageMarkdown` — the CONCATENATED markdown of the whole
     * parent message — per fragment per tick. That field still uses a cheap
     * length check because it only feeds Copy Markdown. The rendered fields
     * (`rawText`, `segmentText`) compare by content: length alone skipped
     * same-length replacements (translation / retry), leaving stale text on
     * screen. Each fragment is small, and frozen rows usually share the same
     * String instance, so reference equality short-circuits the common case.
     */
    class AssistantMarkdownBlock(
        val messageId: String,
        val parentBlockId: String,
        val rawText: String,
        val blockIndex: Int,
        val isLastBlockOfMessage: Boolean,
        val messageIsStreaming: Boolean,
        /** Joined raw markdown of the parent message, used by Copy Markdown. */
        val messageMarkdown: String,
        val showTranslate: Boolean = false,
        val segmentText: String = "",
        val translateWholeReply: Boolean = false,
        private val keySuffix: String = "",
    ) : FlatChatItem() {
        override val key = FlatKeys.of(FlatKeys.KIND_MDBLOCK, messageId, parentBlockId, blockIndex) + keySuffix
        override val contentType = "mdblock"
        override fun withKeySuffix(suffix: String): FlatChatItem = AssistantMarkdownBlock(
            messageId = messageId,
            parentBlockId = parentBlockId,
            rawText = rawText,
            blockIndex = blockIndex,
            isLastBlockOfMessage = isLastBlockOfMessage,
            messageIsStreaming = messageIsStreaming,
            messageMarkdown = messageMarkdown,
            showTranslate = showTranslate,
            segmentText = segmentText,
            translateWholeReply = translateWholeReply,
            keySuffix = suffix,
        )
        /** True when this fragment is the streaming tail of a live message. */
        val isStreaming: Boolean get() = messageIsStreaming && isLastBlockOfMessage
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is AssistantMarkdownBlock) return false
            return messageId == other.messageId &&
                parentBlockId == other.parentBlockId &&
                blockIndex == other.blockIndex &&
                isLastBlockOfMessage == other.isLastBlockOfMessage &&
                messageIsStreaming == other.messageIsStreaming &&
                // Content equality (not length): same-length replacements must invalidate.
                rawText == other.rawText &&
                // Whole-message markdown only feeds Copy Markdown; keep the cheap check.
                messageMarkdown.length == other.messageMarkdown.length &&
                showTranslate == other.showTranslate &&
                segmentText == other.segmentText &&
                translateWholeReply == other.translateWholeReply
        }
        override fun hashCode(): Int {
            var h = messageId.hashCode()
            h = h * 31 + parentBlockId.hashCode()
            h = h * 31 + blockIndex
            h = h * 31 + isLastBlockOfMessage.hashCode()
            h = h * 31 + messageIsStreaming.hashCode()
            h = h * 31 + rawText.length
            h = h * 31 + messageMarkdown.length
            h = h * 31 + if (showTranslate) 1 else 0
            h = h * 31 + segmentText.length
            h = h * 31 + if (translateWholeReply) 1 else 0
            return h
        }
    }

    data class AssistantThinking(
        val messageId: String,
        val block: AssistantBlock,
        val isLast: Boolean,
        // [T-android-thinking-stable-expand] Complete stream signal: message
        // streaming AND no readable reply text after this block (see
        // hasReplyTextAfter). The old trailing-block signal flipped on every
        // tool_use / new thinking block in a multi-round loop, re-triggering
        // the 500ms auto-collapse each round — the reported show/hide
        // flicker. Now it only flips when the reply starts or the stream
        // ends: one collapse per reasoning phase.
        val messageIsStreaming: Boolean,
        // T300: thinking level captured at the message's creation. Null
        // for assistant messages restored from DB (legacy / pre-T300) —
        // the renderer falls back to the chat's current level.
        val messageThinkingLevel: com.openminis.app.data.model.ThinkingLevel? = null,
        private val keySuffix: String = "",
    ) : FlatChatItem() {
        override val key = FlatKeys.of(FlatKeys.KIND_THINKING, messageId, block.id) + keySuffix
        override val contentType = "thinking"
        override fun withKeySuffix(suffix: String): FlatChatItem = copy(keySuffix = suffix)
    }

    /** Collapsed thinking+tools header. Same decoration family as ThinkingBlock. */
    data class AssistantProcessSummary(
        val messageId: String,
        val thinkingCount: Int,
        val toolCount: Int,
        val expanded: Boolean,
        val hasFailure: Boolean,
        /** [T-process-summary-duration] Summed block durations (tool + thinking) for the fold-bar
         *  "· 47s" suffix. 0 when no block carried a duration — the bar then omits the suffix. */
        val totalMs: Long = 0L,
        /** [P-process-card] The run's steps, rendered INSIDE the card when expanded. */
        val steps: List<ProcessStepRef> = emptyList(),
        /** True while the run still has a step in flight. */
        val running: Boolean = false,
        /** "thinking" / "tool" / "" — the live header's current state. */
        val activity: String = "",
        val activityTitle: String = "",
        /** Epoch ms the run's first step started; 0 when unknown. */
        val startedAtMs: Long = 0L,
        private val keySuffix: String = "",
    ) : FlatChatItem() {
        override val key = FlatKeys.of(FlatKeys.KIND_PROCESS, messageId) + keySuffix
        override val contentType = "process"
        override fun withKeySuffix(suffix: String): FlatChatItem = copy(keySuffix = suffix)
    }

    data class AssistantToolUse(
        val messageId: String,
        val block: AssistantBlock,
        val allToolBlocks: List<AssistantBlock>,
        /** True if this is the last cancelled tool in its message — only one Retry button per message. */
        val isLastCancelled: Boolean = false,
        private val keySuffix: String = "",
    ) : FlatChatItem() {
        override val key = FlatKeys.of(FlatKeys.KIND_TOOL, messageId, block.id) + keySuffix
        override val contentType = "tool"
        override fun withKeySuffix(suffix: String): FlatChatItem = copy(keySuffix = suffix)
    }

    /**
     * [T-android-present-tool] A completed `present` call: the deliverable
     * card (PresentDeliverableCard) replaces the generic tool pill. Reuses
     * KIND_TOOL keys so FlatKeys.parse keeps resolving the real messageId,
     * and the dedupe/selection machinery treats the row like a tool row.
     */
    data class AssistantPresentCard(
        val messageId: String,
        val block: AssistantBlock,
        private val keySuffix: String = "",
    ) : FlatChatItem() {
        override val key = FlatKeys.of(FlatKeys.KIND_TOOL, messageId, block.id) + keySuffix
        override val contentType = "tool"
        override fun withKeySuffix(suffix: String): FlatChatItem = copy(keySuffix = suffix)
    }

    data class AssistantInfo(
        val messageId: String,
        val block: AssistantBlock,
        private val keySuffix: String = "",
    ) : FlatChatItem() {
        override val key = FlatKeys.of(FlatKeys.KIND_INFO, messageId, block.id) + keySuffix
        override val contentType = "info"
        override fun withKeySuffix(suffix: String): FlatChatItem = copy(keySuffix = suffix)
    }

    data class AssistantTyping(val messageId: String, private val keySuffix: String = "") : FlatChatItem() {
        override val key = FlatKeys.of(FlatKeys.KIND_TYPING, messageId) + keySuffix
        override val contentType = "typing"
        override fun withKeySuffix(suffix: String): FlatChatItem = copy(keySuffix = suffix)
    }

    data class AssistantError(
        val messageId: String,
        val error: String,
        private val keySuffix: String = "",
    ) : FlatChatItem() {
        override val key = FlatKeys.of(FlatKeys.KIND_ERROR, messageId) + keySuffix
        override val contentType = "error"
        override fun withKeySuffix(suffix: String): FlatChatItem = copy(keySuffix = suffix)
    }

    /**
     * [T-tool-undo-replay] ZCode-style "changes this turn" card payload:
     * per-path net file changes of one completed assistant message. Paths
     * are aggregated at flat-build time (pure, from tool blocks); checkpoint
     * resolution and the actual restore happen at undo time in the
     * ViewModel (see ChatViewModelUndoExt.kt). Only attached to the LAST
     * completed assistant message.
     */
    data class AssistantTurnChanges(
        val messageId: String,
        val changes: List<TurnChanges.PathChange>,
        private val keySuffix: String = "",
    ) : FlatChatItem() {
        override val key = FlatKeys.of(FlatKeys.KIND_TURN_CHANGES, messageId) + keySuffix
        override val contentType = "turnChanges"
        override fun withKeySuffix(suffix: String): FlatChatItem = copy(keySuffix = suffix)
    }

    /**
     * See [AssistantMarkdownBlock] — same cheap-equals rationale.
     */
    class AssistantLegacyContent(
        val messageId: String,
        val content: String,
        val isStreaming: Boolean,
        /** Same as content here (no separate text-block markdown for legacy rows). */
        val messageMarkdown: String = content,
        private val keySuffix: String = "",
    ) : FlatChatItem() {
        override val key = FlatKeys.of(FlatKeys.KIND_LEGACY, messageId) + keySuffix
        override val contentType = "legacy"
        override fun withKeySuffix(suffix: String): FlatChatItem =
            AssistantLegacyContent(messageId, content, isStreaming, messageMarkdown, suffix)
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is AssistantLegacyContent) return false
            return messageId == other.messageId &&
                isStreaming == other.isStreaming &&
                content == other.content &&
                messageMarkdown == other.messageMarkdown
        }
        override fun hashCode(): Int {
            var h = messageId.hashCode()
            h = h * 31 + isStreaming.hashCode()
            h = h * 31 + content.length
            h = h * 31 + messageMarkdown.length
            return h
        }
    }
}

internal fun buildFlatChatItems(
    messages: List<ChatMessage>,
    // [T-android-perf-logging] Optional — when supplied, emit a progress
    // breadcrumb every 100 messages so a low-memory repro shows which batch
    // drives the heap up. Null (default) skips all progress logging, so the
    // hot per-token streaming rebuild path stays log-free.
    sessionId: String? = null,
    // [T-android-stream-pipeline-incremental] Build rows only for
    // messages[fromIndex, size). Neighbor lookbacks (isResumeContinuation)
    // still read the FULL list, so a suffix built with fromIndex > 0 is
    // row-for-row identical to the same span of a full build — rows never
    // depend on later messages, only earlier ones. (Round fold state is the
    // one deliberate exception on the LIVE side: a running round keeps its
    // earlier messages open too, and the frozen prefix rebuild that fires
    // whenever the canonical list changes re-syncs them.)
    fromIndex: Int = 0,
    // Dedupe continuity for split builds: pass the key set of the frozen
    // prefix so the defensive key-collision suffixing behaves exactly as a
    // single full build would.
    seedKeys: Set<String> = emptySet(),
    showCompletedToolCards: Boolean = true,
    foldAiProcess: Boolean = false,
    // [T-android-round-collapse] Card keys — `"<stable round anchor>--<first
    // step id>"` (see [ChatRound.key]). The toggle in ChatScreen adds/removes
    // bar.messageId, which IS that card key, never a bare message id: one
    // message can hold several cards.
    expandedProcessIds: Set<String> = emptySet(),
    activeSubAgentToolIds: Set<String> = emptySet(),
    // [P-process-card-dup] Index the frozen/live builds split at: the frozen
    // prefix passes its own (truncated) size, the live suffix passes its
    // fromIndex, and a plain full build leaves the default -1. A process run
    // whose last block ends exactly at `processCardBoundary - 1` continues
    // into the streamed message, so BOTH builds would fold it and BOTH would
    // emit its card row — the "一次运行两张过程卡" the user saw on a resumed
    // run (two step lists, one stuck ✅ next to one spinner, and collapse
    // state keyed on a row that disappears the next tick). The rule that
    // settles it: the row belongs to the side that can actually SEE the run
    // finish, i.e. the live side. So the frozen build suppresses the row
    // (while still folding the run's blocks — dropping the fold too would
    // leak the steps inline beside the live card), and the live build emits
    // it as the first of its rows. See [ProcessSegment.deferredCard].
    processCardBoundary: Int = -1,
    keepFragmentShapeIds: Set<String> = emptySet(), // [T-reading-viewport-yank] painted turns keep fragment rows
): List<FlatChatItem> {
    val out = mutableListOf<FlatChatItem>()
    val usedKeys = if (seedKeys.isEmpty()) mutableSetOf() else seedKeys.toMutableSet()
    val roundSplit = if (foldAiProcess) {
        splitRounds(messages, activeSubAgentToolIds, processCardBoundary, fromIndex)
    } else null
    // [P-process-card-dup] The card the frozen prefix handed to this suffix
    // build: its run stops at the last frozen message, so its natural row
    // position (that message's blocks) is outside `fromIndex` and would
    // otherwise never be emitted at all. It goes first — directly after the
    // frozen steps it summarises and before the streamed reply that followed
    // them, which is exactly where a full single-pass build would have put it.
    val boundaryCard: Pair<ChatRound, ProcessSegment>? = if (roundSplit != null && fromIndex > 0 &&
        processCardBoundary == fromIndex
    ) {
        roundSplit.roundAt(fromIndex - 1)?.let { round ->
            round.segments.firstOrNull { it.deferredCard && it.lastMessageIdx == fromIndex - 1 }
                ?.let { round to it }
        }
    } else null
    fun dedupe(item: FlatChatItem): FlatChatItem {
        // Defensive: duplicated keys crash LazyColumn. If any slip through, suffix
        // a counter until unique. This should never fire if upstream dedup is
        // correct. The suffix is appended to the KEY only — never to
        // message.id / messageId (that used to desync every key consumer; see
        // FlatKeys KDoc).
        if (usedKeys.add(item.key)) return item
        var n = 2
        while (!usedKeys.add(item.key + "#$n")) n++
        return item.withKeySuffix("#$n")
    }
    // The card row for one process run. Both emission sites (the run's own
    // last block, and the boundary hand-over below) build it here so the two
    // sides can never disagree about the key or the counts.
    fun processCard(round: ChatRound, segment: ProcessSegment): FlatChatItem {
        // The card's own key, so collapsing one card never touches the next
        // one — manual collapse suppresses auto-expand for THIS card only.
        // [T-flatkeys-invariants] The composite lands in FlatKeys.of's messageId slot
        // (':'/'#' rejected) — escape parts INJECTIVELY: a lossy '-' rewrite coupled
        // "grep:121"/"grep-121" fold state; '%' goes FIRST, the key is never decoded.
        val cardKey = "${round.key}--${segment.firstBlockId}".replace("%", "%25").replace(":", "%3A").replace("#", "%23")
        return FlatChatItem.AssistantProcessSummary(
            messageId = cardKey,
            thinkingCount = segment.thinkingCount,
            toolCount = segment.toolCount,
            expanded = cardKey in expandedProcessIds,
            hasFailure = segment.hasFailure,
            totalMs = segment.totalMs,
            steps = segment.steps,
            running = segment.running,
            activity = segment.activity,
            activityTitle = segment.activityTitle,
            startedAtMs = segment.startedAtMs,
        )
    }
    for (idx in fromIndex until messages.size) {
        // [P-process-card-dup] The card the frozen prefix deferred to this
        // suffix build lands FIRST, ahead of every row of the streamed
        // message: under reverseLayout that puts it directly below the steps
        // it summarises and above the reply that followed them — the same
        // order a single-pass build produces.
        if (idx == fromIndex) {
            boundaryCard?.let { (round, segment) -> out.add(dedupe(processCard(round, segment))) }
        }
        val rawMessage = messages[idx]
        // Speaker / sub-agent visibility filters live in [effectiveBlocks] so
        // the round pre-pass and this row loop can never disagree about what
        // counts as a foldable step (the bar's totals must match the rows).
        val effBlocks = effectiveBlocks(rawMessage, activeSubAgentToolIds)
        val message = if (effBlocks.size == rawMessage.toolBlocks.size) rawMessage
        else rawMessage.copy(toolBlocks = effBlocks)
        // [T-android-perf-logging] Per-100-message progress breadcrumb.
        // `out.size` is the running row count, so a sudden jump between two
        // progress lines localizes the heavy batch. Only fires on the
        // full-build path (sessionId != null), never per streaming token.
        if (sessionId != null && idx > 0 && idx % 100 == 0) {
            com.openminis.app.diagnostics.PerfLongCtx.step(
                sessionId,
                "buildFlatChatItems.progress",
                "msgIdx=$idx of=${messages.size} rowsSoFar=${out.size}",
            )
        }
        if (message.role == "user") {
            // [T-android-candidate-bubble-gap] Flag when the previous message
            // is also a user message so the bubble can add a separating top
            // gap — back-to-back candidate / queued sends otherwise have no
            // AssistantHeader between them and visually merge.
            out.add(dedupe(FlatChatItem.UserBubble(message)))
            continue
        }
        // System messages (slash-command notices, compact divider, etc.) render
        // as horizontal-divider rows — no "Minis Ultra" attribution, no card. Skip
        // the assistant header so each info block stands on its own. Mirrors
        // iOS systemDividerRow / compactDividerRow.
        val isSystem = message.role == "system"
        val joinedMarkdown = run {
            val parts = message.toolBlocks
                .filter { it.kind == "text" && it.content.isNotEmpty() }
                .joinToString("\n\n") { it.content }
            if (parts.isNotEmpty()) parts else message.content
        }
        // T83: when Resume creates a fresh assistant bubble after the user
        // stopped a streaming turn, the previous (cancelled) assistant
        // message is right before this one in the list. Visually they should
        // read as one continuous turn — suppress the duplicate "Minis Ultra"
        // header. Skip system rows when looking back since they render as
        // dividers, not as separate speaker turns. iOS achieves this by
        // reusing the existing ChatMessage in runAgentLoop(resumingAt:);
        // we reach the same end-result at the render layer.
        val prevNonSystem = (idx - 1 downTo 0).asSequence()
            .map { messages[it] }
            .firstOrNull { it.role != "system" }
        // Resume reuses the previous assistant turn, so a second unnamed bubble
        // must not grow a second soul header. A different group-chat speaker
        // is a new person and always gets their own mark. Same name means the
        // same model continued, not a new participant.
        val prevSpeaker = prevNonSystem?.speakerName?.trim().orEmpty()
        val thisSpeaker = message.speakerName?.trim().orEmpty()
        val isResumeContinuation = prevNonSystem?.role == "assistant" && prevSpeaker == thisSpeaker

        val blocks = message.toolBlocks
        val toolPillBlocks = blocks.filter { it.kind == "tool_use" }
        val lastThinkingId = blocks.lastOrNull { it.kind == "thinking" }?.id
        val lastTextIdx = blocks.indexOfLast { it.kind == "text" }
        val hasAnyTextBlock = lastTextIdx >= 0
        // Only the last cancelled tool_use in the message gets the Retry button —
        // retryLast() re-runs the whole turn, so one button is enough.
        val lastCancelledToolId = blocks.lastOrNull { it.kind == "tool_use" && it.toolStatus == ToolBlockStatus.CANCELLED }?.id
        // [T-android-round-collapse] One expression replaces the old
        // per-message fold state (hasFoldableProcess + liveThinkingId +
        // processExpanded): a running round is always open (effectiveExpanded
        // = isRunning || expanded), a finished round folds unless the user
        // expanded it, and rounds with ≤ 2 foldable steps never fold at all.
        // roundSplit is null when folding is off, so roundFolded is false.
        val round = roundSplit?.roundAt(idx)
        // [P-process-card] Every process run of ≥ 2 steps is a card, running
        // ones included — an in-flight tool counts as a step of its run, it
        // does not stay in the list beside the card. Its steps leave the
        // list for good — expanding the card renders them INSIDE the card.
        // A card the user has not opened folds its steps; a card they opened
        // (its own key, not the round's) keeps them in the card either way.
        //
        // [P-process-card-single-step] foldedBlockIds is BLOCK-level: only
        // the blocks of runs that actually became cards. A run below the
        // 2-step threshold (a lone thinking before reply text) never cards,
        // so its blocks stay OUT of foldedBlockIds and must keep rendering
        // inline — the old `!roundFolded || in keepVisibleIds` gate hid
        // them whenever ANY card existed in the round, which silently
        // dropped the lone thinking (user: "只有一步思考的气泡被丢弃了").
        val foldedBlockIds: Set<String> =
            if (round == null || isSystem) emptySet() else round.segments.flatMapTo(mutableSetOf()) { it.blockIds }
        val roundFolded = foldedBlockIds.isNotEmpty()
        val replyText = AssistantReplyText.joined(blocks)
        // [T-android-fold-toolonly-blank] A turn whose entire visible payload
        // is completed thinking/tool cards collapses into the process summary.
        // Emitting the AssistantHeader row above an otherwise empty turn left
        // header padding + spacedBy(2.dp) rendered as a large blank band in the
        // reverse-layout list. Compute whether anything besides the summary
        // will actually render and skip the header when it will not.
        val headerVisibleInBlocks = blocks.any { block ->
            when (block.kind) {
                "text" -> block.content.isNotEmpty()
                "info" -> true
                "thinking" -> block.id !in foldedBlockIds
                "tool_use" -> block.id !in foldedBlockIds &&
                    shouldShowProcessToolRow(block, showCompletedToolCards, foldAiProcess)
                else -> false
            }
        }
        val headerHiddenByFold = roundFolded && !headerVisibleInBlocks && message.content.isBlank() && message.error == null
        if (!isSystem && !isResumeContinuation && !headerHiddenByFold) {
            out.add(dedupe(FlatChatItem.AssistantHeader(
                message.id,
                message.speakerName.orEmpty(),
                message.speakerVendor.orEmpty(),
            )))
        }
        blocks.forEachIndexed { index, block ->
            when (block.kind) {
                "text" -> {
                    if (block.content.isNotEmpty()) {
                        val isLastText = index == lastTextIdx
                        // Pattern A: split this text block's content into
                        // independent markdown fragments so each becomes its
                        // own LazyColumn item. Frozen prefix fragments are
                        // anchored separately by LazyList; only the trailing
                        // live fragment can change height during streaming.
                        //
                        // [T-android-defensive-fragment-merge] For a FROZEN
                        // (non-streaming) message, coalesce adjacent
                        // plain-text fragments so a long reply produces a
                        // handful of rows instead of dozens — cuts cold-open
                        // full-build row count ~8x and eases GC pressure on
                        // low-memory devices. The live streaming tail message
                        // keeps fine-grained fragments so only the trailing
                        // paragraph re-parses per token (Pattern A jank
                        // optimization preserved). Code fences stay standalone
                        // either way.
                        val rawFragments = splitMarkdownIntoBlockTexts(block.content)
                        // [T-android-stream-end-reflow-flicker-v18] Preserve
                        // per-fragment FlatChatItem keys across the
                        // streaming→idle boundary. Previously the trailing
                        // text block kept rawFragments only while
                        // `message.isStreaming==true`; the moment it flipped
                        // false the fragments coalesced into fewer rows, all
                        // mdblock:msgId:parentBlockId:N keys for N >= K
                        // suddenly vanished from the flatItems list — the
                        // "整个页面像被重刷" the user reported: LazyColumn
                        // lost every viewport anchor, fell back to numeric
                        // firstVisibleItemIndex, and parked the viewport on
                        // whatever row took that numeric slot.
                        //
                        // Fix: keep the live (== last in the list) text block
                        // on rawFragments regardless of isStreaming; the
                        // boundary that warrants coalesce is "a NEWER
                        // message exists below this one". Until then the key
                        // set the user is scrolled into stays valid.
                        // [T-android-flatitems-sublist-cme] Index scan, not
                        // messages.subList().all{} — subList shares the
                        // parent's modCount and threw CME when the backing
                        // list changed under it.
                        val fragments = if (isLastText && keepFragmentsFor(idx, messages, message.id, keepFragmentShapeIds)) rawFragments else coalesceMarkdownFragments(rawFragments)
                        if (fragments.isEmpty()) {
                            // Defensive: if the splitter returns nothing for
                            // a non-empty input (shouldn't happen), fall back
                            // to a single fragment so content isn't dropped.
                            out.add(dedupe(FlatChatItem.AssistantMarkdownBlock(
                                messageId = message.id,
                                parentBlockId = block.id,
                                rawText = block.content,
                                blockIndex = 0,
                                isLastBlockOfMessage = isLastText && message.isStreaming,
                                messageIsStreaming = message.isStreaming && isLastText,
                                messageMarkdown = joinedMarkdown,
                                showTranslate = !message.isStreaming && block.content.isNotBlank() && (!roundFolded || isLastText),
                                segmentText = if (roundFolded && isLastText) replyText else block.content,
                                translateWholeReply = roundFolded && isLastText && !message.isStreaming && block.content.isNotBlank(),
                            )))
                        } else {
                            fragments.forEachIndexed { fragIdx, raw ->
                                val isLastFragOfText = fragIdx == fragments.lastIndex
                                out.add(dedupe(FlatChatItem.AssistantMarkdownBlock(
                                    messageId = message.id,
                                    parentBlockId = block.id,
                                    rawText = raw,
                                    blockIndex = fragIdx,
                                    isLastBlockOfMessage = isLastText && isLastFragOfText,
                                    messageIsStreaming = message.isStreaming && isLastText,
                                    messageMarkdown = joinedMarkdown,
                                    showTranslate = isLastFragOfText && !message.isStreaming && block.content.isNotBlank() && (!roundFolded || isLastText),
                                    segmentText = if (roundFolded && isLastText && isLastFragOfText) replyText
                                        else if (isLastFragOfText) block.content else "",
                                    translateWholeReply = roundFolded && isLastText && isLastFragOfText && !message.isStreaming && block.content.isNotBlank(),
                                )))
                            }
                        }
                    }
                }
                "thinking" -> {
                    // [P-process-card-single-step] Block-level gate: a
                    // thinking block not owned by any card renders inline,
                    // whether or not sibling runs in the round carded.
                    if (block.id !in foldedBlockIds) {
                        out.add(dedupe(FlatChatItem.AssistantThinking(
                            messageId = message.id,
                            block = block,
                            isLast = block.id == lastThinkingId,
                            messageIsStreaming = message.isStreaming && !hasReplyTextAfter(blocks, index),
                            messageThinkingLevel = message.thinkingLevel,
                        )))
                    }
                }
                "info" -> out.add(dedupe(FlatChatItem.AssistantInfo(
                    messageId = message.id,
                    block = block,
                )))
                // [T-android-present-tool] A completed present call renders
                // as its deliverable card, not a tool pill. present is in
                // isAlwaysVisibleProcessTool, so it never lands inside
                // foldedBlockIds and always reaches this first arm.
                else -> when {
                    isPresentDeliverable(block) -> out.add(dedupe(FlatChatItem.AssistantPresentCard(
                        messageId = message.id,
                        block = block,
                    )))
                    block.id !in foldedBlockIds && shouldShowProcessToolRow(
                        block,
                        showCompletedToolCards = showCompletedToolCards,
                        foldAiProcess = foldAiProcess,
                    ) -> out.add(dedupe(FlatChatItem.AssistantToolUse(
                        messageId = message.id,
                        block = block,
                        allToolBlocks = toolPillBlocks,
                        isLastCancelled = block.id == lastCancelledToolId,
                    )))
                }
            }
            // [P-process-card] The card follows the run's LAST block, so under
            // reverseLayout it sits visually ABOVE the reply that comes next.
            if (round != null && !isSystem) {
                // [P-process-card-dup] A `deferredCard` run is the one the
                // frozen prefix handed to this build — its row is emitted at
                // the head of the live rows instead, never down here at a
                // message the suffix build does not render.
                val segment = round.segments.firstOrNull {
                    it.lastMessageIdx == idx && it.lastBlockId == block.id && !it.deferredCard
                }
                if (segment != null) {
                    out.add(dedupe(processCard(round, segment)))
                }
            }
        }

        // Typing indicator: show while streaming and either (a) no visible
        // content has arrived yet, or (b) we're in the network gap waiting
        // on the model's next response (e.g. after tool results were sent
        // back). Mirrors iOS: `isActiveMessage && (!hasVisibleContent || isAwaitingModelResponse)`.
        //
        // [T-android-typing-hidden-thinking] "Visible" must mean WILL RENDER,
        // not merely "exists". Two blocks used to count as content while
        // drawing nothing, killing the indicator into a blank gap ("thinking
        // 还没等到内容出现就消失了"):
        //  - a "thinking" block when the message's thinking level is OFF —
        //    forced-reasoning models (MiniMax M2, Grok…) still stream
        //    reasoning_content, but ChatScreen suppresses the row when the
        //    snapshot level is disabled (T300), so the user saw nothing;
        //  - a freshly-created "text" block whose content is still empty.
        // A null thinkingLevel snapshot falls back to the chat's CURRENT
        // level in the renderer, which this pure builder can't read — treat
        // it as visible (legacy messages; conservative, old behavior).
        val hasVisibleContent = message.content.isNotEmpty() || blocks.any {
            when (it.kind) {
                "info" -> false
                // [T-android-thinking-forced-visible] A thinking block with
                // content renders (forced-reasoning models stream reasoning
                // even when the request level is OFF), so it counts as
                // visible content for the typing indicator. Empty block =
                // still waiting, same as before.
                "thinking" -> it.content.isNotBlank()
                "text" -> it.content.isNotEmpty()
                else -> true // tool_use pills render immediately
            }
        }
        if (message.isStreaming && (!hasVisibleContent || message.isAwaitingModelResponse)) {
            out.add(dedupe(FlatChatItem.AssistantTyping(message.id)))
        }

        // Legacy fallback: pre-migration sessions stored all text in message.content
        // with no text-kind blocks. Render it after blocks in that case only.
        if (!hasAnyTextBlock && message.content.isNotEmpty()) {
            out.add(dedupe(FlatChatItem.AssistantLegacyContent(
                messageId = message.id,
                content = message.content,
                isStreaming = message.isStreaming,
            )))
        }

        // Inline error banner — [T-stale-sticker] tail assistant row only.
        message.error?.takeIf { idx == messages.indexOfLast { m -> m.role == "assistant" } }?.let {
            out.add(dedupe(FlatChatItem.AssistantError(message.id, it)))
        }

        // [T-tool-undo-replay] ZCode-style "changes this turn" card on the
        // LAST completed assistant message only: earlier turns' snapshots
        // are stale relative to later edits, and undoing an old turn now
        // would clobber newer work. Streaming rows don't get the card —
        // mutating files mid-turn corrupts agent state. Aggregation is
        // pure (tool blocks only); checkpoint resolution is deferred to
        // undo time in the ViewModel.
        if (!message.isStreaming &&
            idx == messages.indexOfLast { m -> m.role == "assistant" }
        ) {
            val changes = TurnChanges.collect(message.toolBlocks)
            if (changes.isNotEmpty()) {
                out.add(dedupe(FlatChatItem.AssistantTurnChanges(message.id, changes)))
            }
        }
    }
    return out
}

// ── [P1-3] Row rhythm ───────────────────────────────────────────────────
//
// Vertical spacing between list rows, replacing the flat LazyColumn
// spacedBy(2.dp) plus per-row ad-hoc paddings. flatItems is oldest-first and
// rendered via asReversed() under reverseLayout, so the row at index p-1
// renders directly ABOVE the row at index p — the "top gap" of row p is the
// visual gap between p-1 and p, and it is applied as top padding on row p.
//
// Rhythm (taixu ChatMessageList-derived, adapted to our row kinds):
//  - above a user bubble: 12dp turn boundary (16dp between back-to-back
//    user bubbles — candidate/queued pairs, T-android-candidate-bubble-gap);
//  - above an assistant header: 16dp after a user bubble
//    (T-android-user-assistant-spacing-16), else 12dp;
//  - process row → process row: 2.5dp (dense activity cluster);
//  - process row → reply text: 4dp (process hands off to the answer);
//  - header → first row of its turn: 4dp;
//  - md fragment → md fragment of the SAME message: 2dp (paragraph flow);
//  - everything else: 8dp (default breath).

internal val ChatRowDefaultGap: Dp = 8.dp

internal fun isProcessRow(item: FlatChatItem): Boolean =
    item is FlatChatItem.AssistantThinking ||
        item is FlatChatItem.AssistantToolUse ||
        item is FlatChatItem.AssistantProcessSummary

private fun isTextRow(item: FlatChatItem): Boolean =
    item is FlatChatItem.AssistantMarkdownBlock

internal fun flatItemTopGap(prev: FlatChatItem?, cur: FlatChatItem): Dp = when {
    cur is FlatChatItem.UserBubble ->
        if (prev is FlatChatItem.UserBubble) 16.dp else 12.dp
    cur is FlatChatItem.AssistantHeader ->
        if (prev is FlatChatItem.UserBubble) 16.dp else 12.dp
    prev == null -> 0.dp
    isTextRow(cur) && isTextRow(prev) &&
        (prev as? FlatChatItem.AssistantMarkdownBlock)?.messageId ==
        (cur as? FlatChatItem.AssistantMarkdownBlock)?.messageId -> 2.dp
    isProcessRow(prev) && isProcessRow(cur) -> 2.5.dp
    isProcessRow(prev) && isTextRow(cur) -> 4.dp
    prev is FlatChatItem.AssistantHeader -> 4.dp
    else -> ChatRowDefaultGap
}

/**
 * [T-android-thinking-stable-expand] True when a readable text block sits
 * after [idx] — the reply has started, so this block's reasoning phase is
 * over. A tool_use does NOT count: in a multi-round tool loop the next
 * round's thinking follows it. Blank text ("\n\n" before a tool call) is
 * not reply text, matching flushSegment's isNotBlank() contract.
 */
internal fun hasReplyTextAfter(blocks: List<AssistantBlock>, idx: Int): Boolean {
    for (i in idx + 1 until blocks.size) {
        val b = blocks[i]
        if (b.kind == "text" && b.content.isNotBlank()) return true
    }
    return false
}
