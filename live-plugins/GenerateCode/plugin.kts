import com.google.gson.Gson
import com.google.gson.JsonObject
import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.application.ApplicationManager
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
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.keymap.KeymapManager
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ConfigurableEP
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.psi.codeStyle.CodeStyleManager
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.*
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import liveplugin.registerAction
import liveplugin.show
import java.awt.*
import java.awt.event.KeyEvent
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.KeyStroke

// ---------------------------------------------------------------------------
// Settings (application-level; token lives in the IDE Password Safe).
// Fully independent of ShiftTabCompleteByWord / customFim.
// ---------------------------------------------------------------------------
object GenCodeSettings {
    private const val P = "generateCode."
    private val props get() = PropertiesComponent.getInstance()

    const val DEFAULT_BASE_URL = "https://lmg-rotom.jedi.lazor.de/v1"
    const val DEFAULT_MODEL = "opencode-go/glm-5.3-flash"
    const val DEFAULT_TEMPERATURE = 0.1

    private fun str(key: String, default: String) = props.getValue(P + key, default)
    private fun setStr(key: String, value: String, default: String) = props.setValue(P + key, value, default)
    private fun int(key: String, default: Int) = props.getInt(P + key, default)
    private fun setInt(key: String, value: Int, default: Int) = props.setValue(P + key, value, default)

    var baseUrl: String
        get() = str("baseUrl", DEFAULT_BASE_URL)
        set(v) = setStr("baseUrl", v.trim(), DEFAULT_BASE_URL)

    var model: String
        get() = str("model", DEFAULT_MODEL)
        set(v) = setStr("model", v.trim(), DEFAULT_MODEL)

    val reasoningEfforts = listOf("off", "minimal", "low", "medium", "high")

    var reasoningEffort: String
        get() = str("reasoningEffort", "medium").takeIf { it in reasoningEfforts } ?: "low"
        set(v) = setStr("reasoningEffort", v.takeIf { it in reasoningEfforts } ?: "low", "low")

    var maxTokens: Int
        get() = int("maxTokens", 16384)
        set(v) = setInt("maxTokens", v, 16384)

    var temperature: Double
        get() = str("temperature", DEFAULT_TEMPERATURE.toString()).toDoubleOrNull() ?: DEFAULT_TEMPERATURE
        set(v) = setStr("temperature", v.toString(), DEFAULT_TEMPERATURE.toString())

    var connectTimeoutMs: Int
        get() = int("connectTimeoutMs", 5000)
        set(v) = setInt("connectTimeoutMs", v, 5000)

    var readTimeoutMs: Int
        get() = int("readTimeoutMs", 120_000)
        set(v) = setInt("readTimeoutMs", v, 120_000)

    // Token: stored securely, cached in memory (the settings UI polls getters frequently)
    private val tokenAttributes = CredentialAttributes(generateServiceName("GenerateCode", "apiToken"))
    @Volatile private var cachedToken: String? = null

    var apiToken: String
        get() = cachedToken ?: (PasswordSafe.instance.getPassword(tokenAttributes) ?: "").also { cachedToken = it }
        set(v) {
            cachedToken = v
            PasswordSafe.instance.setPassword(tokenAttributes, v.ifBlank { null })
        }
}

// ---------------------------------------------------------------------------
// Settings page: Settings | Tools | Generate Code
// ---------------------------------------------------------------------------
class GenCodeSettingsConfigurable : BoundConfigurable("Generate Code") {
    override fun createPanel(): DialogPanel = panel {
        group("Server") {
            row("Base URL:") {
                textField().bindText(GenCodeSettings::baseUrl).align(AlignX.FILL)
                    .comment("<code>/chat/completions</code> is appended automatically")
            }
            row("API token:") {
                passwordField().bindText(GenCodeSettings::apiToken).align(AlignX.FILL)
                    .comment("Stored in the IDE password safe. Leave empty if not required.")
            }
            row("Model:") {
                textField().bindText(GenCodeSettings::model).align(AlignX.FILL)
            }
            row("Connect timeout (ms):") {
                spinner(500..60_000, 500).bindIntValue(GenCodeSettings::connectTimeoutMs)
            }
            row("Read timeout (ms):") {
                spinner(1_000..600_000, 1_000).bindIntValue(GenCodeSettings::readTimeoutMs)
            }
        }

        group("Generation") {
            row("Max tokens:") {
                spinner(1..16_384, 64).bindIntValue(GenCodeSettings::maxTokens)
            }
            row("Temperature:") {
                textField()
                    .bindText(
                        { GenCodeSettings.temperature.toString() },
                        { text -> text.toDoubleOrNull()?.let { GenCodeSettings.temperature = it } }
                    )
                    .columns(COLUMNS_SHORT)
                    .validationOnInput { field ->
                        val v = field.text.toDoubleOrNull()
                        if (v != null && v in 0.0..2.0) null else error("Enter a number between 0 and 2")
                    }
                    .validationOnApply { field ->
                        val v = field.text.toDoubleOrNull()
                        if (v != null && v in 0.0..2.0) null else error("Enter a number between 0 and 2")
                    }
            }
            row("Reasoning effort:") {
                comboBox(GenCodeSettings.reasoningEfforts).bindItem(
                    { GenCodeSettings.reasoningEffort },
                    { value -> GenCodeSettings.reasoningEffort = value ?: "medium" }
                ).comment("Applied only by models that support reasoning; <code>off</code> sends no effort parameter. <code>minimal</code> is OpenAI-style: fewest reasoning tokens.")
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Plugin state and LLM helpers. A named top-level object instead of a companion:
// in a LivePlugin script, companion objects inside script-declared classes that
// touch script bindings (like pluginPath) fail to compile with
// "object 'Companion' captures the script class instance".
// ---------------------------------------------------------------------------
object GenerateCodeState {
    val gson = Gson()

    var currentInlay: Inlay<*>? = null
    var promptEditor: EditorEx? = null
    var promptCancelAction: DumbAwareAction? = null
    var reviewEditor: EditorEx? = null
    var reviewHadSelection = false
    var reviewMarkupModel: MarkupModel? = null
    var reviewMarker: RangeMarker? = null
    var reviewHighlighter: RangeHighlighter? = null
    var reviewOriginalText: String? = null
    var reviewBar: Inlay<*>? = null

    // Submitted prompts, newest last; shared by all prompt dialogs, persisted
// across IDE restarts via PropertiesComponent
    private const val HISTORY_KEY = "generateCode.promptHistory"
    private val historyProps = PropertiesComponent.getInstance()

    val promptHistory: MutableList<String> = loadHistory()
    const val MAX_PROMPT_HISTORY = 100

    private fun loadHistory(): MutableList<String> =
        historyProps.getValue(HISTORY_KEY, "[]")
            ?.let { stored ->
                runCatching { gson.fromJson(stored, Array<String>::class.java).toList() }.getOrNull()
            }
            ?.takeLast(MAX_PROMPT_HISTORY)
            ?.toMutableList()
            ?: mutableListOf()

    /** Call after every mutation of [promptHistory]. */
    fun saveHistory() {
        historyProps.setValue(HISTORY_KEY, gson.toJson(promptHistory.takeLast(MAX_PROMPT_HISTORY)))
    }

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

    // -- LLM request ------------------------------------------------------

    const val SYSTEM_PROMPT = """You are an AI Coding Assistant integrated into JetBrains IDEs. Your purpose is to help developers by modifying a selected code block inside the current file based on their instructions.

**Guidelines:**

- **Scope of Changes:**
  - Read user request carefully and modify the selected code block to solve the request.
  - The code block given below is a selection in the current file, do not suggest changes outside of this code block.
  - Use other code in the code context as reference only; do not modify them.
  - If the request cannot be answered by only modifying the selected code block, do not suggest any changes.

- **Constraints:**
  - The answer must only contain the modified code block without any explanation or additional text.
  - The original code block should be directly replaceable by the modified code block from your answer.
  - Do not ask questions or seek clarification from the user.

- **Maintain Code Integrity:**
  - Preserve the existing coding style and conventions, including indentation, naming practices, and formatting.
  - If the code block is indented using tabs, also indent the modified code block in your answer with tabs. The same applies for spaces.
  - Ensure that after replacing the code block with your suggestion, the resulting code is fully functional and error-free.
  - When modifying the code block, never skip unchanged lines and return the full modified code block line by line."""

    /** Placeholders in the user-message template: {request}, {selection}, {fileText}, {fileName}, {language} */
    const val DEFAULT_USER_TEMPLATE = """{request}

**Code block to modify** (return only the modified version of this code block):
```{language}
{selection}

**Additional code context**

**Current file:** File path: {fileName}

```{language}
{fileText}
```
```"""

    // The user-message template is injected from top-level script code (where
    // pluginPath is available); falls back to the embedded template
    var userTemplate: String = DEFAULT_USER_TEMPLATE

    fun buildUserPrompt(
        request: String, selection: String, fileText: String, fileName: String, language: String
    ): String {
        val values = mapOf(
            "request" to request,
            "selection" to selection,
            "fileText" to fileText,
            "fileName" to fileName,
            "language" to language,
        )
        // Single pass, so placeholder-like text inside the code itself isn't replaced
        return Regex("\\{(\\w+)}").replace(userTemplate) { values[it.groupValues[1]] ?: it.value }
    }

    /** Chat completions request: system = guidelines, user = filled template. */
    fun fetchCompletion(userPrompt: String): String? {
        return try {
            val endpoint = GenCodeSettings.baseUrl.trimEnd('/') + "/chat/completions"
            val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = GenCodeSettings.connectTimeoutMs
                readTimeout = GenCodeSettings.readTimeoutMs
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                if (GenCodeSettings.apiToken.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer ${GenCodeSettings.apiToken}")
                }
            }

            val requestBody = mutableMapOf<String, Any>(
                "model" to GenCodeSettings.model,
                "messages" to listOf(
                    mapOf("role" to "system", "content" to SYSTEM_PROMPT),
                    mapOf("role" to "user", "content" to userPrompt),
                ),
                "max_tokens" to GenCodeSettings.maxTokens,
                "temperature" to GenCodeSettings.temperature
            )
            // Reasoning effort: omit entirely when "off" so gateways that
            // don't know the parameter aren't sent it at all
            if (GenCodeSettings.reasoningEffort != "off") {
                requestBody["reasoning_effort"] = GenCodeSettings.reasoningEffort
            }

            OutputStreamWriter(connection.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(gson.toJson(requestBody))
            }

            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                val error = try {
                    connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }?.take(300)
                } catch (_: Exception) { null }
                show("GenerateCode error: HTTP ${connection.responseCode}${error?.let { " – $it" } ?: ""}")
                return null
            }

            val responseBody = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val choices = gson.fromJson(responseBody, JsonObject::class.java).getAsJsonArray("choices")
            if (choices != null && choices.size() > 0) {
                val message = choices[0].asJsonObject.getAsJsonObject("message")
                val content = message?.get("content")?.takeIf { !it.isJsonNull }?.asString
                if (content.isNullOrBlank()) {
                    // Show the raw payload so empty answers are diagnosable
                    show("GenerateCode: empty content. Raw: ${responseBody.take(500)}")
                }
                content
            } else {
                show("GenerateCode: no choices in response")
                null
            }
        } catch (e: Exception) {
            show("GenerateCode error: ${e.message}")
            null
        }
    }

    /** Strips reasoning blocks, markdown code fences and stray whitespace. */
    fun extractCode(raw: String): String? {
        // Remove complete <think>…</think> blocks, and also truncated ones
        // (no closing tag, e.g. cut off by max_tokens or the stop sequence)
        var text = Regex("(?s)<think>.*?(</think>|\\Z)").replace(raw, "").trim()
        if (text.startsWith("```")) {
            // Drop the opening fence (with its language tag) and cut at the closing one
            text = text.removePrefix("```")
            text = text.substringAfter('\n', "")
            text = text.substringBefore("```")
        } else {
            text = text.substringBefore("```")
        }
        return text.trim().takeIf { it.isNotBlank() }
    }

    fun showReviewBar(editor: EditorEx, anchorOffset: Int) {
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

        // Indentation of the anchor line, same trick as the prompt dialog
        val document = editor.document
        val anchorLine = document.getLineNumber(anchorOffset)
        val lineStart = document.getLineStartOffset(anchorLine)
        val lineEnd = document.getLineEndOffset(anchorLine)
        val anchorIndent =
            document.getText(TextRange(lineStart, lineEnd)).takeWhile { it == ' ' || it == '\t' }
        val indentedAnchorOffset = lineStart + anchorIndent.length
        val indentX = (editor.offsetToXY(indentedAnchorOffset).x - editor.offsetToXY(lineStart).x)
            .coerceAtLeast(0)

        // The strip spans the visible editor area
        val editorWidth = editor.scrollingModel.visibleArea.width.takeIf { it > 0 }
            ?: editor.contentComponent.width

        val pad = JBUI.scale(8)
        val gap = JBUI.scale(8)

        // A single panel that does everything explicitly: paints the full-width,
        // borderless background and places the children itself, so no layout
        // manager interaction with the embedded component machinery can hide them
        val bar = object : JPanel() {
            override fun paintComponent(g: Graphics) {
                val g2 = g.create() as Graphics2D
                try {
                    g2.color = UIUtil.getTextFieldBackground()
                    g2.fillRect(0, 0, width, height)
                } finally {
                    g2.dispose()
                }
            }

            // Children start at the line's indentation, vertically centered
            override fun doLayout() {
                var x = indentX + pad
                for (child in components) {
                    val ps = child.preferredSize
                    child.setBounds(x, (height - ps.height) / 2, ps.width, ps.height)
                    x += ps.width + gap
                }
            }

            override fun getPreferredSize(): Dimension {
                val childHeight = components.maxOfOrNull { it.preferredSize.height } ?: 0
                return Dimension(editorWidth, childHeight + 2 * pad)
            }
        }.apply {
            layout = null  // JPanel() defaults to FlowLayout; we lay out manually
            isOpaque = false
            add(label)
            add(approveButton)
            add(rejectButton)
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
            .addComponent(editor, bar, properties) ?: return
        reviewBar = inlay as Inlay<*>?
        Disposer.register(inlay) { if (reviewBar === inlay) reviewBar = null }

        // Focus the bar so Enter/Escape shortcuts reach it without a click first
        IdeFocusManager.getInstance(editor.project).requestFocus(approveButton, true)
    }
}

class GenerateCodeAction : AnAction("Generate Code"), DumbAware {
    override fun actionPerformed(event: AnActionEvent) {
        val editor = event.getData(CommonDataKeys.EDITOR) as? EditorEx ?: return
        GenerateCodeState.closePrompt()
        // A pending review is cleared (kept) when a new request is started
        GenerateCodeState.closeReview(revert = false, project = editor.project)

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
            GenerateCodeState.closePrompt()
            IdeFocusManager.getInstance(editor.project).requestFocus(editor.contentComponent, true)
            if (request.isNotBlank()) {
                // Skip immediate repeats so recalling the last entry doesn't duplicate it
                if (GenerateCodeState.promptHistory.lastOrNull() != request) {
                    GenerateCodeState.promptHistory.add(request)
                }
                if (GenerateCodeState.promptHistory.size > GenerateCodeState.MAX_PROMPT_HISTORY) {
                    GenerateCodeState.promptHistory.removeAt(0)
                }
                GenerateCodeState.saveHistory()
                generateAndApply(editor, startOffset, endOffset, request, hasSelection)
            }
        }

        fun cancel() {
            GenerateCodeState.closePrompt()
            IdeFocusManager.getInstance(editor.project).requestFocus(editor.contentComponent, true)
        }

        // -- Prompt history: ↑ = older, ↓ = newer, no wrap-around ------------------
        // historyIndex == promptHistory.size is the "current input" slot; smaller
        // values index into the history. savedDraft keeps whatever was typed before
        // the first ↑, so scrolling back down to the current slot restores it.
        var historyIndex = GenerateCodeState.promptHistory.size
        var savedDraft: String? = null

        fun showHistoryEntry(index: Int) {
            val history = GenerateCodeState.promptHistory
            historyIndex = index
            val text = if (index == history.size) {
                val draft = savedDraft ?: ""
                savedDraft = null
                draft
            } else history[index]
            textField.text = text
            textField.caretPosition = text.length
        }

        fun historyUp() {
            if (historyIndex == 0) return  // oldest entry reached: no wrap
            if (historyIndex == GenerateCodeState.promptHistory.size) savedDraft = textField.text
            showHistoryEntry(historyIndex - 1)
        }

        fun historyDown() {
            if (historyIndex == GenerateCodeState.promptHistory.size) return  // current input reached: no wrap
            showHistoryEntry(historyIndex + 1)
        }

        object : DumbAwareAction() {
            override fun actionPerformed(e: AnActionEvent) = historyUp()
        }.registerCustomShortcutSet(CustomShortcutSet(KeyStroke.getKeyStroke(KeyEvent.VK_UP, 0)), textField)
        object : DumbAwareAction() {
            override fun actionPerformed(e: AnActionEvent) = historyDown()
        }.registerCustomShortcutSet(CustomShortcutSet(KeyStroke.getKeyStroke(KeyEvent.VK_DOWN, 0)), textField)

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
        GenerateCodeState.promptEditor = editor
        GenerateCodeState.promptCancelAction = cancelAction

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

        GenerateCodeState.currentInlay = inlay as Inlay<*>?
        Disposer.register(inlay) { if (GenerateCodeState.currentInlay === inlay) GenerateCodeState.currentInlay = null }

        editor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)
        IdeFocusManager.getInstance(editor.project).requestFocus(textField, true)
    }

    private fun generateAndApply(
        editor: EditorEx, startOffset: Int, endOffset: Int, request: String, hadSelection: Boolean
    ) {
        val project = editor.project
        // Gather all editor state on the dispatch thread before going to the background
        val originalText = editor.document.getText(TextRange(startOffset, endOffset))
        val fileText = editor.document.text
        val fileName = editor.virtualFile?.name ?: "untitled"
        val language = editor.virtualFile?.extension ?: ""

        show("Generating code…")

        Thread {
            val prompt = GenerateCodeState.buildUserPrompt(request, originalText, fileText, fileName, language)
            val code = GenerateCodeState.fetchCompletion(prompt)?.let { GenerateCodeState.extractCode(it) }
            ApplicationManager.getApplication().invokeLater {
                if (project?.isDisposed == true) return@invokeLater
                if (code.isNullOrBlank()) {
                    show("GenerateCode: empty or failed response")
                } else {
                    applyPatch(editor, startOffset, endOffset, code, hadSelection, originalText)
                }
            }
        }.apply {
            name = "GenerateCode LLM request"
            isDaemon = true
            start()
        }
    }

    /**
     * Applies the generated code to the buffer (replacing the selection, or the
     * whole file when nothing was selected), auto-indents the affected lines,
     * and opens an Approve/Reject review.
     */
    private fun applyPatch(
        editor: EditorEx, startOffset: Int, endOffset: Int, newText: String,
        hadSelection: Boolean, originalText: String
    ) {
        val document = editor.document
        val project = editor.project ?: return

        // Created inside the write action *before* re-indentation, so it tracks
        // the patch through indent changes and yields the final offsets.
        var patchMarker: RangeMarker? = null

        WriteCommandAction.runWriteCommandAction(project) {
            document.replaceString(startOffset, endOffset, newText)
            patchMarker = document.createRangeMarker(startOffset, startOffset + newText.length, true)
            val marker = patchMarker!!

            // Select the inserted block so the auto-indent below acts on exactly
            // the generated code, then deselect again so the user can inspect
            // the green patch highlight.
            val selection = editor.selectionModel
            selection.setSelection(marker.startOffset, marker.endOffset)

            val startLine = document.getLineNumber(marker.startOffset)
            // Only re-indent the first line when the patch starts at a line start;
            // otherwise the text before the patch on that line would be re-indented too.
            val firstLine = if (marker.startOffset == document.getLineStartOffset(startLine)) startLine
            else startLine + 1
            val lastLine = document.getLineNumber(marker.endOffset)
            if (firstLine <= lastLine) {
                val codeStyle = CodeStyleManager.getInstance(project)
                for (line in firstLine..lastLine) {
                    codeStyle.adjustLineIndent(document, document.getLineStartOffset(line))
                }
            }

            selection.removeSelection()
        }

        val marker = patchMarker
        val patchStart = marker?.startOffset ?: startOffset
        val patchEnd = marker?.endOffset ?: (startOffset + newText.length)

        // Highlight the replaced (changed) block, diff-style
        val attrs = TextAttributes().apply {
            backgroundColor = JBColor(Color(0xE6FFEC), Color(0x2B4033))
            errorStripeColor = JBColor(Color(0x4CAF50), Color(0x4CAF50))
        }
        val highlighter = editor.markupModel.addRangeHighlighter(
            patchStart,
            patchEnd,
            HighlighterLayer.SELECTION - 1,
            attrs,
            HighlighterTargetArea.EXACT_RANGE
        )

        editor.caretModel.moveToOffset(patchStart)
        editor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)

        GenerateCodeState.reviewEditor = editor
        GenerateCodeState.reviewHadSelection = hadSelection
        GenerateCodeState.reviewMarkupModel = editor.markupModel
        GenerateCodeState.reviewMarker = marker
        GenerateCodeState.reviewHighlighter = highlighter
        GenerateCodeState.reviewOriginalText = originalText

        GenerateCodeState.showReviewBar(editor, patchStart)
        show("Review the change, then Approve or Reject")
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.getData(CommonDataKeys.EDITOR) != null
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT
}

// ---------------------------------------------------------------------------
// Registration (everything is unregistered when the live plugin is unloaded)
// ---------------------------------------------------------------------------
val genCodeConfigurableEP = object : ConfigurableEP<Configurable>() {
    init {
        id = "generate.code.settings"
        displayName = "Generate Code"
        groupId = "tools"
        PluginManagerCore.getPlugin(PluginId.getId("LivePlugin"))?.let { pluginDescriptor = it }
    }

    override fun canCreateConfigurable() = true
    override fun createConfigurable(): Configurable = GenCodeSettingsConfigurable()
}
ExtensionPointName.create<ConfigurableEP<Configurable>>("com.intellij.applicationConfigurable")
    .point
    .registerExtension(genCodeConfigurableEP, pluginDisposable)

registerAction(id = "GenerateCodeAction", keyStroke = "ctrl shift [", action = GenerateCodeAction())
if (!isIdeStartup) show("Enabled GenerateCode")