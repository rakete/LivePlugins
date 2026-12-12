import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.keymap.KeymapManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.RangeMarker
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.impl.EditorEmbeddedComponentManager
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.MarkupModel
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import liveplugin.registerAction
import liveplugin.show
import java.awt.*
import java.awt.event.KeyEvent
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.KeyStroke

class GenerateCodeAction : AnAction("Generate Code"), DumbAware {
    override fun actionPerformed(event: AnActionEvent) {
        val editor = event.getData(CommonDataKeys.EDITOR) as? EditorEx ?: return
        closePrompt()
        // A pending review is cleared (kept) when a new request is started
        closeReview(revert = false, project = editor.project)

        val document = editor.document
        val selection = editor.selectionModel

        // Selection range, or the whole file when nothing is selected
        val hasSelection = selection.hasSelection()
        val startOffset = if (hasSelection) selection.selectionStart else 0
        val endOffset = if (hasSelection) selection.selectionEnd else document.textLength

        val textField = JBTextField().apply {
            emptyText.text = "Prompt to change selected code. Use ↓↑ for history."
            border = JBUI.Borders.empty()
            isOpaque = false
        }

        // Rounded "card" around the text field, like the JetBrains AI prompt
        val card = object : JPanel(BorderLayout()) {
            override fun paintComponent(g: Graphics) {
                val g2 = g.create() as Graphics2D
                try {
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                    val arc = JBUI.scale(12)
                    g2.color = background
                    g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
                    g2.color = JBColor.border()
                    g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
                } finally {
                    g2.dispose()
                }
            }
        }.apply {
            isOpaque = false
            background = UIUtil.getTextFieldBackground()
            border = JBUI.Borders.empty(10, 14)
            add(textField, BorderLayout.CENTER)
        }

        fun submit() {
            val request = textField.text.trim()
            closePrompt()
            IdeFocusManager.getInstance(editor.project).requestFocus(editor.contentComponent, true)
            if (request.isNotBlank()) applyPatch(editor, startOffset, endOffset, request, hasSelection)
        }

        fun cancel() {
            closePrompt()
            IdeFocusManager.getInstance(editor.project).requestFocus(editor.contentComponent, true)
        }

        // Component-local shortcuts win over editor actions (EditorEnter / EditorEscape)
        object : DumbAwareAction() {
            override fun actionPerformed(e: AnActionEvent) = submit()
        }.registerCustomShortcutSet(CustomShortcutSet(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0)), textField)
        val escapeShortcuts = KeymapManager.getInstance().activeKeymap.getShortcuts(IdeActions.ACTION_EDITOR_ESCAPE)
        val escapeSet = if (escapeShortcuts.isEmpty()) {
            CustomShortcutSet(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0)) // fallback
        } else {
            CustomShortcutSet(*escapeShortcuts)
        }
        val cancelAction = object : DumbAwareAction() {
            override fun actionPerformed(e: AnActionEvent) = cancel()
        }
        // Cancel when Escape is pressed while the prompt is focused...
        cancelAction.registerCustomShortcutSet(escapeSet, textField)
        // ...or anywhere in the current editor buffer
        cancelAction.registerCustomShortcutSet(escapeSet, editor.contentComponent)
        // Remember the editor-scoped shortcut so it can be unregistered when the prompt closes
        promptEditor = editor
        promptCancelAction = cancelAction

        // Anchor the prompt above the first line of the selection (or the caret line)
        val anchorLine = document.getLineNumber(if (hasSelection) startOffset else editor.caretModel.offset)
        val anchorOffset = document.getLineStartOffset(anchorLine)

        val properties = EditorEmbeddedComponentManager.Properties(
            EditorEmbeddedComponentManager.ResizePolicy.none(),
            null,          // gutter icon renderer
            true,          // relatesToPrecedingText
            true,          // showAbove the anchor line
            0,             // priority
            anchorOffset
        )

        // Align the inlay with the indentation of the first line of the current
        // selection, or the current line if there is no selection
        val anchorLineEnd = document.getLineEndOffset(document.getLineNumber(anchorOffset))
        val anchorIndent =
            document.getText(TextRange(anchorOffset, anchorLineEnd)).takeWhile { it == ' ' || it == '\t' }
        val indentedAnchorOffset = anchorOffset + anchorIndent.length

        // Block inlays are always aligned to the left edge of the text area
        // (see BlockInlay.getPosition), so align the card visually instead.
        val indentX = editor.offsetToXY(indentedAnchorOffset).x - editor.offsetToXY(anchorOffset).x

        val wrapper = JPanel(BorderLayout()).apply {
            isOpaque = false
            border = javax.swing.border.EmptyBorder(JBUI.scale(2), indentX, JBUI.scale(2), JBUI.scale(2))
            add(card, BorderLayout.CENTER)
            preferredSize = Dimension(JBUI.scale(620), card.preferredSize.height)
        }

        val inlay = EditorEmbeddedComponentManager.getInstance()
            .addComponent(editor, wrapper, properties) ?: return

        currentInlay = inlay as Inlay<*>?
        Disposer.register(inlay) { if (currentInlay === inlay) currentInlay = null }

        editor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)
        IdeFocusManager.getInstance(editor.project).requestFocus(textField, true)
    }

    /**
     * Test stand-in for the LLM call: builds a "patch" that inserts the request
     * as a comment above the target block, applies it to the buffer and opens
     * an Approve/Reject review like the JetBrains AI GenerateCode feature.
     */
    private fun applyPatch(editor: EditorEx, startOffset: Int, endOffset: Int, request: String, hadSelection: Boolean) {
        val document = editor.document
        val originalText = document.getText(TextRange(startOffset, endOffset))

        // Indentation of the block's first line, reused for the comment
        val line = document.getLineNumber(startOffset)
        val lineStart = document.getLineStartOffset(line)
        val indent = document.getText(TextRange(lineStart, startOffset)).takeWhile { it == ' ' || it == '\t' }

        val comment = "$indent// request: $request\n"
        val patchedText = comment + originalText

        WriteCommandAction.runWriteCommandAction(editor.project) {
            document.replaceString(startOffset, endOffset, patchedText)
        }

        // Track the patched range so reject works even if offsets shifted while inspecting
        val marker = document.createRangeMarker(startOffset, startOffset + patchedText.length, true)

        // Highlight only the inserted (changed) lines, diff-style
        val attrs = TextAttributes().apply {
            backgroundColor = JBColor(Color(0xE6FFEC), Color(0x2B4033))
            errorStripeColor = JBColor(Color(0x4CAF50), Color(0x4CAF50))
        }
        val highlighter = editor.markupModel.addRangeHighlighter(
            startOffset,
            startOffset + comment.length,
            HighlighterLayer.SELECTION - 1,
            attrs,
            HighlighterTargetArea.EXACT_RANGE
        )

        editor.caretModel.moveToOffset(startOffset)
        editor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)

        reviewEditor = editor
        reviewHadSelection = hadSelection
        reviewMarkupModel = editor.markupModel
        reviewMarker = marker
        reviewHighlighter = highlighter
        reviewOriginalText = originalText

        // Clear the active selection so the green patch highlight is visible
        editor.selectionModel.removeSelection()

        showReviewBar(editor, startOffset)
        show("Review the change, then Approve or Reject")
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.getData(CommonDataKeys.EDITOR) != null
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    companion object {
        private var currentInlay: Inlay<*>? = null
        private var promptEditor: EditorEx? = null
        private var promptCancelAction: DumbAwareAction? = null
        private var reviewEditor: EditorEx? = null
        private var reviewHadSelection = false
        private var reviewMarkupModel: MarkupModel? = null
        private var reviewMarker: RangeMarker? = null
        private var reviewHighlighter: RangeHighlighter? = null
        private var reviewOriginalText: String? = null
        private var reviewBar: Inlay<*>? = null

        fun closePrompt() {
            currentInlay?.let { Disposer.dispose(it) }
            currentInlay = null
            // Unregister the editor-wide Escape shortcut so Escape works normally again
            promptCancelAction?.let { action ->
                promptEditor?.let { editor -> action.unregisterCustomShortcutSet(editor.contentComponent) }
            }
            promptCancelAction = null
            promptEditor = null
        }

        fun closeReview(revert: Boolean, project: Project?) {
            reviewBar?.let { Disposer.dispose(it) }
            reviewBar = null
            val markupModel = reviewMarkupModel
            val highlighter = reviewHighlighter
            if (markupModel != null && highlighter != null) {
                markupModel.removeHighlighter(highlighter)
            }
            reviewMarkupModel = null
            reviewHighlighter = null
            val marker = reviewMarker
            reviewMarker = null
            val original = reviewOriginalText
            reviewOriginalText = null
            if (revert && marker?.isValid == true && original != null) {
                WriteCommandAction.runWriteCommandAction(project) {
                    marker.document.replaceString(marker.startOffset, marker.endOffset, original)
                }
                // Restore the selection that was saved before the patch was applied.
                // Offsets are derived from the marker so they stay correct even if
                // offsets shifted while inspecting.
                reviewEditor?.let { editor ->
                    if (reviewHadSelection) {
                        val selStart = marker.startOffset
                        val selEnd = selStart + original.length
                        editor.selectionModel.setSelection(selStart, selEnd)
                        editor.caretModel.moveToOffset(selEnd)
                        editor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)
                    }
                }
            }
            reviewEditor = null
            reviewHadSelection = false
        }

        private fun showReviewBar(editor: EditorEx, anchorOffset: Int) {
            fun approve() {
                closeReview(revert = false, project = editor.project)
                IdeFocusManager.getInstance(editor.project).requestFocus(editor.contentComponent, true)
                show("Changes applied")
            }
            fun reject() {
                closeReview(revert = true, project = editor.project)
                IdeFocusManager.getInstance(editor.project).requestFocus(editor.contentComponent, true)
                show("Changes rejected")
            }

            val label = JLabel("Accept the change?").apply { font = font.deriveFont(Font.PLAIN) }
            val approveButton = JButton("Approve")
            val rejectButton = JButton("Reject")
            approveButton.addActionListener { approve() }
            rejectButton.addActionListener { reject() }

            val bar = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
                isOpaque = false
                add(label)
                add(approveButton)
                add(rejectButton)
            }

            val wrapper = JPanel(BorderLayout()).apply {
                isOpaque = false
                border = JBUI.Borders.empty(4, 4)
                add(bar, BorderLayout.CENTER)
            }

            // Enter approves, Escape rejects, like the prompt card
            object : DumbAwareAction() {
                override fun actionPerformed(e: AnActionEvent) = approve()
            }.registerCustomShortcutSet(CustomShortcutSet(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0)), bar)
            val escapeShortcuts = KeymapManager.getInstance().activeKeymap.getShortcuts(IdeActions.ACTION_EDITOR_ESCAPE)
            val escapeSet = if (escapeShortcuts.isEmpty()) {
                CustomShortcutSet(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0)) // fallback
            } else {
                CustomShortcutSet(*escapeShortcuts)
            }
            object : DumbAwareAction() {
                override fun actionPerformed(e: AnActionEvent) = reject()
            }.registerCustomShortcutSet(escapeSet, bar)

            val properties = EditorEmbeddedComponentManager.Properties(
                EditorEmbeddedComponentManager.ResizePolicy.none(),
                null,
                true,
                true,
                0,
                anchorOffset
            )
            val inlay = EditorEmbeddedComponentManager.getInstance()
                .addComponent(editor, wrapper, properties) ?: return
            reviewBar = inlay as Inlay<*>?
            Disposer.register(inlay) { if (reviewBar === inlay) reviewBar = null }

            // Focus the bar so Enter/Escape shortcuts reach it without a click first
            IdeFocusManager.getInstance(editor.project).requestFocus(approveButton, true)
        }
    }
}

registerAction(id = "GenerateCodeAction", keyStroke = "ctrl shift [", action = GenerateCodeAction())
if (!isIdeStartup) show("Enabled GenerateCode")