import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.impl.EditorEmbeddedComponentManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import liveplugin.registerAction
import liveplugin.show
import java.awt.*
import java.awt.event.KeyEvent
import javax.swing.JPanel
import javax.swing.KeyStroke

class GenerateCodeAction : AnAction("Generate Code"), DumbAware {
    override fun actionPerformed(event: AnActionEvent) {
        val editor = event.getData(CommonDataKeys.EDITOR) as? EditorEx ?: return
        closePrompt()

        // Anchor the prompt above the first line of the selection (or the caret line)
        val document = editor.document
        val anchorLine = document.getLineNumber(editor.selectionModel.selectionStart)
        val anchorOffset = document.getLineStartOffset(anchorLine)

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

        // Outer transparent wrapper gives vertical spacing and a fixed width
        val wrapper = JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.empty(6, 4)
            add(card, BorderLayout.CENTER)
            preferredSize = Dimension(JBUI.scale(620), card.preferredSize.height + JBUI.scale(12))
        }

        fun submit() {
            val request = textField.text.trim()
            closePrompt()
            IdeFocusManager.getInstance(editor.project).requestFocus(editor.contentComponent, true)
            if (request.isNotBlank()) show("Request: $request")
        }

        fun cancel() {
            closePrompt()
            IdeFocusManager.getInstance(editor.project).requestFocus(editor.contentComponent, true)
        }

        // Component-local shortcuts win over editor actions (EditorEnter / EditorEscape)
        object : DumbAwareAction() {
            override fun actionPerformed(e: AnActionEvent) = submit()
        }.registerCustomShortcutSet(CustomShortcutSet(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0)), textField)
        object : DumbAwareAction() {
            override fun actionPerformed(e: AnActionEvent) = cancel()
        }.registerCustomShortcutSet(CustomShortcutSet(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0)), textField)

        val properties = EditorEmbeddedComponentManager.Properties(
            EditorEmbeddedComponentManager.ResizePolicy.none(),
            null,          // gutter icon renderer
            true,          // relatesToPrecedingText
            true,          // showAbove the anchor line
            0,             // priority
            anchorOffset
        )
        val inlay = EditorEmbeddedComponentManager.getInstance()
            .addComponent(editor, wrapper, properties) ?: return

        currentInlay = inlay as Inlay<*>?
        Disposer.register(inlay) { if (currentInlay === inlay) currentInlay = null }

        editor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)
        IdeFocusManager.getInstance(editor.project).requestFocus(textField, true)
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.getData(CommonDataKeys.EDITOR) != null
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    companion object {
        private var currentInlay: Inlay<*>? = null

        fun closePrompt() {
            currentInlay?.let { Disposer.dispose(it) }
            currentInlay = null
        }
    }
}

registerAction(id = "GenerateCodeAction", keyStroke = "ctrl shift [", action = GenerateCodeAction())
if (!isIdeStartup) show("Enabled GenerateCode")