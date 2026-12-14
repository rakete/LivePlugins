import com.google.gson.Gson
import com.google.gson.JsonObject
import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.generateServiceName
import com.intellij.diff.comparison.ComparisonManager
import com.intellij.diff.comparison.ComparisonPolicy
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
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.impl.EditorEmbeddedComponentManager
import com.intellij.openapi.editor.impl.FontInfo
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
import com.intellij.openapi.progress.DumbProgressIndicator
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.codeStyle.CodeStyleManager
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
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
import javax.swing.ScrollPaneConstants
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import kotlin.math.abs
import com.intellij.openapi.application.ReadAction   // was: com.intellij.openapi.application.readAction
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent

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
    val reviewHighlighters = mutableListOf<RangeHighlighter>()
    var reviewOriginalText: String? = null
    var reviewBar: Inlay<*>? = null
    val reviewInlays = mutableListOf<Inlay<*>>()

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
        if (markupModel != null) {
            for (highlighter in reviewHighlighters) {
                markupModel.removeHighlighter(highlighter)
            }
        }
        reviewInlays.forEach { Disposer.dispose(it) }
        reviewInlays.clear()
        reviewHighlighters.clear()
        reviewMarkupModel = null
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
  - If the request cannot be answered by only modifying the selected code block, do not suggest any changes. Explain why using the `CANNOT_CHANGE:` format below.

- **Output Format (Unified Diff):**
  - Return ONLY a standard unified diff (`--- a/selection`, `+++ b/selection`, `@@ -l,s +l,s @@`) representing the changes to the selected code block, without any explanation or additional text.
  - Include 3 lines of unchanged context before and after each change, prefixed with a single space ` `.
  - Prefix added lines with `+` and removed lines with `-`.
  - Context lines (prefixed with ` `) and removed lines (prefixed with `-`) MUST be copied character-for-character from the code block given below — same wording, same variables, same template expressions, same indentation. Treat them as a verbatim quote of the original, never a correction of it.
  - If you change ANYTHING in a line — even a single variable name, number or expression — that line must NOT appear as context. Emit it as a `-` line (exactly as it is in the code block) immediately followed by the `+` line with your change.
  - Line numbers in `@@ ... @@` are relative to the selected code block (starting at line 1).
  - Do not ask questions or seek clarification from the user.

- **When You Cannot Change the Code:**
  - If you cannot fulfill the request by modifying only the selected code block (for example, it would require changes outside the selection, the request is ambiguous, or it is not possible), do not return a diff.
  - Instead, respond with a single line in this exact form: `CANNOT_CHANGE: <reason>` where `<reason>` briefly explains why the change is not possible and what the user could change in their request to make it possible.
  - Do not ask questions or add any other text.

- **Maintain Code Integrity:**
  - Preserve the existing coding style and conventions, including indentation, naming practices, and formatting.
  - If the code block is indented using tabs, also indent the diff lines with tabs. The same applies for spaces.
  - Ensure that after applying your diff, the resulting code is fully functional and error-free."""

    /** Placeholders: {request}, {selection}, {fileText}, {fileName}, {language}, {references} */
    const val DEFAULT_USER_TEMPLATE = """{request}

**Code block to modify** (return only a unified diff for this code block):
```{language}
{selection}    

**Additional code context**

**Current file:** File path: {fileName}

```
{fileText}
```

{references}"""



    // The user-message template is injected from top-level script code (where
    // pluginPath is available); falls back to the embedded template
    var userTemplate: String = DEFAULT_USER_TEMPLATE

    fun buildUserPrompt(
        request: String, selection: String, fileText: String, fileName: String, language: String,
        references: String = ""
    ): String {
        val values = mapOf(
            "request" to request,
            "selection" to selection,
            "fileText" to fileText,
            "fileName" to fileName,
            "language" to language,
            "references" to references,
        )
        val filled = Regex("\\{(\\w+)}").replace(userTemplate) { values[it.groupValues[1]] ?: it.value }
        // Templates without the placeholder still get the attachments appended
        return if (references.isNotBlank() && !userTemplate.contains("{references}")) "$filled\n\n$references" else filled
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
    fun cleanResponse(raw: String): String {
        var text = Regex("(?s)<think>.*?(</think>|\\Z)").replace(raw, "").trim()
        if (text.startsWith("```")) {
            text = text.removePrefix("```")
            text = text.substringAfter('\n', "")
            text = text.substringBeforeLast("```")
        } else {
            text = text.substringBeforeLast("```")
        }
        return text.trim()
    }

    fun extractCode(raw: String): String? = cleanResponse(raw).takeIf { it.isNotBlank() }

    /**
     * Explanation when the LLM reports it cannot change the code. Recognises
     * `CANNOT_CHANGE:`; as a fallback, any non-diff response for a non-empty
     * block is treated as the explanation (models don't always use the marker).
     */
    fun extractReason(rawResponse: String, originalIsBlank: Boolean): String? {
        val cleaned = cleanResponse(rawResponse)
        if (cleaned.isBlank()) return null
        val marker = "CANNOT_CHANGE:"
        if (cleaned.startsWith(marker, ignoreCase = true)) {
            return cleaned.substring(marker.length).trim().takeIf { it.isNotBlank() }
        }
        if (cleaned.contains("@@")) return null   // it's a diff, not a reason
        if (originalIsBlank) return null          // plain code for an empty block
        return cleaned
    }

    private class DiffHunk(
        val expectedOldLine: Int, // 0-based hint from @@ -l,s +l,s @@
        val rawLines: List<String> // each starts with ' ', '+', or '-'
    )

    /** A run of lines the diff removed; they used to sit at the start of line [patchLine] of the patched block. */
    class DeletedBlock(val patchLine: Int, val lines: List<String>)

    class DiffResult(val patchedText: String, val deletions: List<DeletedBlock>)

    /** A file attached in the prompt dialog as read-only extra context. */
    class ReferenceFile(val path: String, val language: String, val text: String)

    private const val MAX_REFERENCE_CHARS_PER_FILE = 60_000

    /** Reads attached files; call from a background thread. Open documents win over disk content. */
    fun readReferences(files: List<VirtualFile>): List<ReferenceFile> {
        if (files.isEmpty()) return emptyList()
        return ReadAction.compute<List<ReferenceFile>, RuntimeException> {
            files.mapNotNull { file ->
                runCatching {
                    val text = FileDocumentManager.getInstance().getDocument(file)?.text
                        ?: VfsUtilCore.loadText(file)
                    val clipped = if (text.length > MAX_REFERENCE_CHARS_PER_FILE)
                        text.take(MAX_REFERENCE_CHARS_PER_FILE) + "\n… truncated (${text.length} chars total)"
                    else text
                    ReferenceFile(file.path, file.extension ?: "", clipped)
                }.getOrNull()
            }
        }
    }

    fun buildReferencesBlock(references: List<ReferenceFile>): String {
        if (references.isEmpty()) return ""
        return buildString {
            append("**Reference files** (context only — do not modify them, do not diff them)\n")
            for (ref in references) {
                append("\n**File:** ").append(ref.path).append("\n```").append(ref.language).append("\n")
                append(ref.text.trimEnd()).append("\n```\n")
            }
        }.trimEnd()
    }

    private fun parseUnifiedDiffHunks(rawDiff: String): List<DiffHunk> {
        val lines = rawDiff.replace("\r\n", "\n").lines()
        val hunks = mutableListOf<DiffHunk>()
        val headerRegex = Regex("""^@@\s*-(\d+)(?:,\d+)?\s*\+(\d+)(?:,\d+)?\s*@@.*$""")
        var i = 0

        while (i < lines.size) {
            val line = lines[i]
            if (line.startsWith("@@")) {
                val match = headerRegex.matchEntire(line)
                val startOld = (match?.groupValues?.get(1)?.toIntOrNull() ?: 1).coerceAtLeast(1) - 1
                i++
                val hunkLines = mutableListOf<String>()
                while (i < lines.size && !lines[i].startsWith("@@") && !lines[i].startsWith("--- ") && !lines[i].startsWith("+++ ")) {
                    val hl = lines[i]
                    when {
                        hl.startsWith("+") || hl.startsWith("-") || hl.startsWith(" ") -> hunkLines += hl
                        hl.startsWith("\\") -> { /* ignore "\ No newline at end of file" */ }
                        else -> hunkLines += " $hl" // bare context line (e.g. empty line without leading space)
                    }
                    i++
                }
                // Trim trailing artificial blank line if split() produced one at the very end of the diff
                if (i == lines.size && hunkLines.lastOrNull() == " ") {
                    hunkLines.removeAt(hunkLines.lastIndex)
                }
                if (hunkLines.isNotEmpty()) {
                    hunks += DiffHunk(startOld, hunkLines)
                }
            } else {
                i++
            }
        }
        return hunks
    }

    /**
     * Parses a unified diff from [rawResponse] and applies its hunks to [original],
     * matching context/removed lines near the hunk header's line hint (with fallback
     * to whitespace-trimmed matching if indentation drifted).
     */
    fun applyUnifiedDiff(original: String, rawResponse: String): DiffResult? {
        val cleanDiff = extractCode(rawResponse) ?: return null
        val normalizedOriginal = original.replace("\r\n", "\n")

        if (!cleanDiff.contains("@@")) {
            if (normalizedOriginal.isBlank()) return DiffResult(cleanDiff.replace("\r\n", "\n"), emptyList())
            show("GenerateCode: response is not a valid unified diff")
            return null
        }

        val hunks = parseUnifiedDiffHunks(cleanDiff)
        if (hunks.isEmpty()) {
            show("GenerateCode: no diff hunks found in response")
            return null
        }

        val hadTrailingNewline = normalizedOriginal.endsWith("\n")
        val workLines = if (normalizedOriginal.isEmpty()) {
            mutableListOf()
        } else {
            normalizedOriginal.removeSuffix("\n").split("\n").toMutableList()
        }

        // Lines of the original that themselves start with '+' or '-' are ambiguous
        // inside a diff: a raw line "-foo" may be a deletion of "foo" or a context
        // line whose content is "-foo" (when the leading space was dropped).
        // Remember them up front and use that to classify each raw diff line.
        val originalLineSet = workLines.toHashSet()
        val plainOriginalLineSet = workLines
            .filter { !it.startsWith("+") && !it.startsWith("-") }
            .toHashSet()

        fun diffLineKind(hl: String): Char {
            val prefix = hl[0]
            if (prefix != '+' && prefix != '-') return ' '   // plain context line
            val content = hl.substring(1)
            return when (prefix) {
                '-' -> when {
                    content in plainOriginalLineSet -> '-'   // deletes a plain original line
                    hl in originalLineSet -> ' '             // original line itself starts with '-'
                    else -> '-'
                }
                else -> when {
                    hl in originalLineSet -> ' '             // original line itself starts with '+'
                    else -> '+'
                }
            }
        }

        var searchStart = 0
        var lineOffset = 0

        val deletions = mutableListOf<DeletedBlock>()
        for ((idx, hunk) in hunks.withIndex()) {
            val oldLines = hunk.rawLines.filter { diffLineKind(it) != '+' }.map { it.substring(1) }
            val newLines = hunk.rawLines.filter { diffLineKind(it) != '-' }.map { it.substring(1) }

            if (oldLines.isEmpty()) {
                // Pure insertion hunk
                val insertAt = (hunk.expectedOldLine + lineOffset).coerceIn(searchStart, workLines.size)
                workLines.addAll(insertAt, newLines)
                searchStart = insertAt + newLines.size
                lineOffset += newLines.size
                continue
            }

            val hintIndex = (hunk.expectedOldLine + lineOffset).coerceIn(searchStart, workLines.size)

            fun findMatch(ignoreTrailingWs: Boolean, ignoreAllLeadingTrailingWs: Boolean): Int {
                val maxStart = workLines.size - oldLines.size
                if (maxStart < 0) return -1

                fun matchesAt(pos: Int): Boolean {
                    for (j in oldLines.indices) {
                        val a = workLines[pos + j]
                        val b = oldLines[j]
                        val eq = when {
                            ignoreAllLeadingTrailingWs -> a.trim() == b.trim()
                            ignoreTrailingWs -> a.trimEnd() == b.trimEnd()
                            else -> a == b
                        }
                        if (!eq) return false
                    }
                    return true
                }

                // Prefer matches >= searchStart closest to hintIndex, then fallback to earlier in the block
                val forwardCandidates = (searchStart..maxStart).sortedBy { abs(it - hintIndex) }
                for (pos in forwardCandidates) {
                    if (matchesAt(pos)) return pos
                }
                for (pos in 0 until searchStart.coerceAtMost(maxStart + 1)) {
                    if (matchesAt(pos)) return pos
                }
                return -1
            }

            val matchPos = findMatch(ignoreTrailingWs = false, ignoreAllLeadingTrailingWs = false)
                .takeIf { it >= 0 }
                ?: findMatch(ignoreTrailingWs = true, ignoreAllLeadingTrailingWs = false)
                    .takeIf { it >= 0 }
                ?: findMatch(ignoreTrailingWs = true, ignoreAllLeadingTrailingWs = true)

            if (matchPos < 0) {
                show("GenerateCode: failed to apply diff hunk #${idx + 1}")
                return null
            }

            // Apply the hunk line by line, recording where '-' lines were removed so
            // deleted content can be shown as red ghosts even inside modified blocks
            var cursor = matchPos
            var pending = mutableListOf<String>()
            fun flushDeleted() {
                if (pending.isNotEmpty()) {
                    deletions += DeletedBlock(cursor, pending.toList())
                    pending = mutableListOf()
                }
            }
            for (hl in hunk.rawLines) {
                val content = hl.substring(1)
                when {
                    diffLineKind(hl) == '-' -> pending += workLines.removeAt(cursor)
                    diffLineKind(hl) == '+' -> { flushDeleted(); workLines.add(cursor, content); cursor++ }
                    else -> { flushDeleted(); cursor++ }   // context line
                }
            }
            flushDeleted()

            searchStart = matchPos + hunk.rawLines.count { diffLineKind(it) != '-' }
            lineOffset += newLines.size - oldLines.size
        }

        val joined = workLines.joinToString("\n")
        val patched = if (hadTrailingNewline && joined.isNotEmpty()) "$joined\n" else joined
        return DiffResult(patched, deletions)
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
        val anchorLine = document.getLineNumber(anchorOffset.coerceIn(0, document.textLength))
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
            anchorOffset.coerceIn(0, document.textLength)
        )
        val inlay = EditorEmbeddedComponentManager.getInstance()
            .addComponent(editor, bar, properties) ?: return
        reviewBar = inlay as Inlay<*>?
        Disposer.register(inlay) { if (reviewBar === inlay) reviewBar = null }

        // Focus the bar so Enter/Escape shortcuts reach it without a click first
        IdeFocusManager.getInstance(editor.project).requestFocus(approveButton, true)
    }
}

/** Paints the deleted lines of a diff hunk on a red background. */
class DeletedLinesPanel(editor: EditorEx, rawLines: List<String>) : JPanel() {
    private val font = editor.colorsScheme.getFont(EditorFontType.PLAIN)
    private val fm = FontInfo.getFontMetrics(font, FontInfo.getFontRenderContext(editor.contentComponent))
    private val lineHeight = editor.lineHeight
    private val pad = JBUI.scale(4)
    private val bg = JBColor(Color(0xFFE3E4), Color(0x4A2A2B))
    private val fg = JBColor(Color(0xB3261E), Color(0xF2B8B5))

    // Strip the indentation shared by all deleted lines and re-apply it as a left
    // offset, so the ghost lines up with the surrounding code
    private val indent: String
    private val lines: List<String>
    private val indentWidth: Int

    init {
        val nonBlank = rawLines.filter { it.isNotBlank() }
        indent = nonBlank
            .minByOrNull { it.takeWhile { c -> c == ' ' || c == '\t' }.length }
            ?.takeWhile { c -> c == ' ' || c == '\t' }
            ?: ""
        indentWidth = fm.stringWidth(indent)
        lines = rawLines.map { it.removePrefix(indent).replace("\t", "    ") }
        isOpaque = false
        setFont(font)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.font = font
            g2.color = bg
            g2.fillRect(0, 0, width, height)
            g2.color = fg
            var y = (lineHeight - fm.height) / 2 + fm.ascent
            for (line in lines) {
                g2.drawString(line, indentWidth, y)
                y += lineHeight
            }
        } finally {
            g2.dispose()
        }
    }

    override fun getPreferredSize(): Dimension =
        Dimension(indentWidth + (lines.maxOfOrNull { fm.stringWidth(it) } ?: 0) + pad, lines.size * lineHeight)
}

class GenerateCodeAction : AnAction("Generate Code"), DumbAware {
    override fun actionPerformed(event: AnActionEvent) {
        val editor = event.getData(CommonDataKeys.EDITOR) as? EditorEx ?: return
        GenerateCodeState.closePrompt()
        // A pending review is cleared (kept) when a new request is started
        GenerateCodeState.closeReview(revert = false, project = editor.project)

        val document = editor.document
        val selection = editor.selectionModel

        // Selection range expanded to full lines, or the whole file when nothing is selected
        val hasSelection = selection.hasSelection()
        val startOffset = if (hasSelection) {
            document.getLineStartOffset(document.getLineNumber(selection.selectionStart))
        } else 0
        val endOffset = if (hasSelection) {
            val selEnd = selection.selectionEnd
            val endLine = document.getLineNumber(selEnd)
            if (selEnd > selection.selectionStart && selEnd == document.getLineStartOffset(endLine)) {
                document.getLineEndOffset(endLine - 1)
            } else {
                document.getLineEndOffset(endLine)
            }
        } else document.textLength

        // Anchor the prompt above the first line of the selection (or the caret line)
        val anchorLine = document.getLineNumber(if (hasSelection) startOffset else editor.caretModel.offset)
        val anchorOffset = document.getLineStartOffset(anchorLine)

        // Align the inlay with the indentation of the first line of the current
        // selection, or the current line if there is no selection
        val anchorLineEnd = document.getLineEndOffset(document.getLineNumber(anchorOffset))
        val anchorIndent =
            document.getText(TextRange(anchorOffset, anchorLineEnd)).takeWhile { it == ' ' || it == '\t' }
        val indentedAnchorOffset = anchorOffset + anchorIndent.length

        // Block inlays are always aligned to the left edge of the text area
        // (see BlockInlay.getPosition), so align the card visually instead.
        val indentX = editor.offsetToXY(indentedAnchorOffset).x - editor.offsetToXY(anchorOffset).x

        val promptPadX = JBUI.scale(10)
        val promptPadTop = JBUI.scale(8)

        val plusLeft = promptPadX            // the ONLY knob for the + horizontal position
        val plusGap = JBUI.scale(4)
        val plusRowTop = JBUI.scale(2)       // gap between the last text line and the +
        val plusRowBottom = promptPadTop    // space under the + inside the card

        // -- Multi-line prompt input ------------------------------------------------
        // Grows with content (including pasted multi-line text); Shift+Enter inserts
        // a newline, plain Enter submits.
        val totalWidth = JBUI.scale(620)
        val maxPromptLines = 12
        val promptAreaWidth = totalWidth - indentX - JBUI.scale(2) * 2 - promptPadX * 2

        val promptArea = object : JBTextArea() {
            // Height from the *visual* line count: long lines soft-wrap (character-
            // based, so the estimate is exact), capped with a scrollbar beyond the cap
            override fun getPreferredSize(): Dimension {
                val rowHeight = getRowHeight().coerceAtLeast(1)
                val innerWidth = (promptAreaWidth - insets.left - insets.right).coerceAtLeast(10)
                val fm = getFontMetrics(font)
                val text = getText()   // javax.swing JTextArea.getText(); 'document' here is the outer editor DocumentEx local
                val visualLines = text.split('\n').sumOf { line ->
                    Math.ceil(fm.stringWidth(line) / innerWidth.toDouble()).toInt().coerceAtLeast(1)
                }
                return Dimension(promptAreaWidth, visualLines.coerceAtMost(maxPromptLines) * rowHeight + insets.top + insets.bottom)
            }
        }.apply {
            lineWrap = true
            wrapStyleWord = false   // char wrap: matches the height estimate above
            border = JBUI.Borders.empty()
            isOpaque = false
            emptyText.text = "Prompt to change selected code. Use ↓↑ for history."
        }

        val promptScroll = JBScrollPane(promptArea).apply {
            border = JBUI.Borders.empty(promptPadTop, promptPadX, 0, promptPadX)   // was: JBUI.Borders.empty()
            isOpaque = false
            viewport.isOpaque = false
            verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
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
            border = JBUI.Borders.empty()
            add(promptScroll, BorderLayout.CENTER)
        }

        val reasonContainer = JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { isOpaque = false }

        val wrapper = object : JPanel(BorderLayout()) {
            override fun getPreferredSize(): Dimension = Dimension(
                totalWidth,
                card.preferredSize.height + reasonContainer.preferredSize.height + JBUI.scale(2) * 2
            )
        }.apply {
            isOpaque = false
            border = javax.swing.border.EmptyBorder(JBUI.scale(2), indentX, JBUI.scale(2), JBUI.scale(2))
            add(card, BorderLayout.NORTH)
            add(reasonContainer, BorderLayout.SOUTH)
        }

        // -- Reference files: read-only context sent with the request ---------------
        val referenceFiles = mutableListOf<VirtualFile>()

        val attachRow = JPanel(FlowLayout(FlowLayout.LEFT, plusGap, 0)).apply {
            isOpaque = false
            // vgap is 0 on purpose: FlowLayout would add it above AND below the child,
            // so vertical spacing is done here with explicit top/bottom insets instead
            border = JBUI.Borders.empty(plusRowTop, plusLeft - plusGap, plusRowBottom, promptPadX)
        }

        fun makeReferenceChip(file: VirtualFile): JComponent {
            val nameLabel = JLabel(file.name).apply {
                font = UIUtil.getLabelFont().deriveFont(Font.PLAIN)
                foreground = UIUtil.getLabelForeground()
                toolTipText = file.path
                border = JBUI.Borders.emptyRight(JBUI.scale(6))
            }
            val closeLabel = JLabel("✕").apply {
                font = UIUtil.getLabelFont().deriveFont(Font.PLAIN, UIUtil.getLabelFont().size2D - 1f)
                foreground = UIUtil.getLabelForeground()
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                toolTipText = "Remove reference"
            }
            val chip = object : JPanel(BorderLayout(0, 0)) {
                override fun paintComponent(g: Graphics) {
                    val g2 = g.create() as Graphics2D
                    try {
                        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                        val arc = JBUI.scale(9)
                        g2.color = JBColor(Color(0xEDEFF2), Color(0x3A3D42))
                        g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
                        g2.color = JBColor.border()
                        g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
                    } finally {
                        g2.dispose()
                    }
                }
            }.apply {
                isOpaque = false
                border = JBUI.Borders.empty(2, 8, 2, 6)
                add(nameLabel, BorderLayout.CENTER)
                add(closeLabel, BorderLayout.EAST)
            }
            closeLabel.addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    referenceFiles.remove(file)
                    attachRow.remove(chip)
                    attachRow.revalidate(); attachRow.repaint()
                    wrapper.revalidate()
                    IdeFocusManager.getInstance(editor.project).requestFocus(promptArea, true)
                }
            })
            return chip
        }

        // Small grey rounded "+" button; the glyph is drawn by hand so it stays
        // crisp and centred at any scale factor
        val plusButton = object : JButton() {
            override fun getPreferredSize() = Dimension(JBUI.scale(18), JBUI.scale(18))

            override fun paintComponent(g: Graphics) {
                val g2 = g.create() as Graphics2D
                try {
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                    val arc = JBUI.scale(5)
                    g2.color = if (model.isRollover) JBColor(Color(0xDFE2E6), Color(0x4A4E55))
                    else JBColor(Color(0xEDEFF2), Color(0x3C3F45))
                    g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
                    g2.color = JBColor.border()
                    g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)

                    g2.color = UIUtil.getLabelForeground()
                    val thick = JBUI.scale(1).coerceAtLeast(1)
                    val arm = JBUI.scale(8)
                    val cx = width / 2
                    val cy = height / 2
                    g2.fillRect(cx - arm / 2, cy - thick / 2, arm, thick)   // horizontal arm
                    g2.fillRect(cx - thick / 2, cy - arm / 2, thick, arm)   // vertical arm
                } finally {
                    g2.dispose()
                }
            }
        }.apply {
            isContentAreaFilled = false
            isBorderPainted = false
            isFocusPainted = false
            isFocusable = false                    // keep keyboard focus in the prompt
            isOpaque = false
            isRolloverEnabled = true
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            toolTipText = "Add files as additional reference"
            addChangeListener { repaint() }        // repaint when the rollover state flips
            addActionListener {
                val descriptor = FileChooserDescriptorFactory.createMultipleFilesNoJarsDescriptor()
                    .withTitle("Add Files as Reference")
                    .withDescription("The selected files are sent with the request as read-only context")
                val defaultDir = editor.project?.basePath
                    ?.let { basePath ->
                        com.intellij.openapi.vfs.LocalFileSystem.getInstance()
                            .refreshAndFindFileByPath(basePath)
                    }
                    ?: editor.virtualFile?.parent
                val chosen = FileChooserFactory.getInstance()
                    .createFileChooser(descriptor, editor.project, wrapper)
                    .choose(editor.project, defaultDir)
                var added = false
                for (file in chosen) {
                    if (file.isDirectory || file == editor.virtualFile) continue
                    if (referenceFiles.any { it == file }) continue
                    referenceFiles += file
                    attachRow.add(makeReferenceChip(file))   // stays after the +
                    added = true
                }
                if (added) {
                    attachRow.revalidate(); attachRow.repaint()
                    wrapper.revalidate()
                }
                IdeFocusManager.getInstance(editor.project).requestFocus(promptArea, true)
            }
        }
        attachRow.add(plusButton)
        card.add(attachRow, BorderLayout.SOUTH)

        var generating = false
        var promptClosed = false

        fun clearReason() {
            if (reasonContainer.componentCount == 0) return
            reasonContainer.removeAll()
            reasonContainer.revalidate(); reasonContainer.repaint()
            wrapper.revalidate()
        }

        fun showReason(reason: String) {
            val font = editor.colorsScheme.getFont(EditorFontType.PLAIN)
            val fm = FontInfo.getFontMetrics(font, FontInfo.getFontRenderContext(editor.contentComponent))
            val maxWidth = (totalWidth - indentX - JBUI.scale(28)).coerceAtLeast(JBUI.scale(80))
            val wrapped = reason.replace("\r\n", "\n").split("\n").flatMap { line ->
                if (fm.stringWidth(line) <= maxWidth) return@flatMap listOf(line)
                val out = mutableListOf<String>()
                var current = ""
                for (word in line.split(' ')) {
                    val candidate = if (current.isEmpty()) word else "$current $word"
                    if (fm.stringWidth(candidate) > maxWidth && current.isNotEmpty()) {
                        out += current; current = word
                    } else current = candidate
                }
                if (current.isNotEmpty()) out += current
                out
            }
            reasonContainer.removeAll()
            reasonContainer.add(DeletedLinesPanel(editor, listOf("The LLM could not change the code:") + wrapped))
            reasonContainer.revalidate(); reasonContainer.repaint()
            wrapper.revalidate()
            IdeFocusManager.getInstance(editor.project).requestFocus(promptArea, true)
        }

        fun submit() {
            val request = promptArea.text.trim()
            if (request.isBlank()) {
                GenerateCodeState.closePrompt()
                IdeFocusManager.getInstance(editor.project).requestFocus(editor.contentComponent, true)
                return
            }
            if (generating) return
            generating = true
            clearReason()
            if (GenerateCodeState.promptHistory.lastOrNull() != request) {
                GenerateCodeState.promptHistory.add(request)
            }
            if (GenerateCodeState.promptHistory.size > GenerateCodeState.MAX_PROMPT_HISTORY) {
                GenerateCodeState.promptHistory.removeAt(0)
            }
            GenerateCodeState.saveHistory()
            generateAndApply(
                editor, startOffset, endOffset, request, hasSelection, referenceFiles.toList(),
                onReason = { reason ->
                    generating = false
                    if (!promptClosed) showReason(reason)
                },
                onSuccess = {
                    generating = false
                    promptClosed = true
                    GenerateCodeState.closePrompt()
                    IdeFocusManager.getInstance(editor.project).requestFocus(editor.contentComponent, true)
                }
            )
        }

        fun cancel() {
            promptClosed = true
            generating = false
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
            promptArea.text = text
            promptArea.caretPosition = text.length
        }

//        fun moveCaretVertically(delta: Int): Boolean {
//            val pos = promptArea.caretPosition
//            val line = promptArea.getLineOfOffset(pos)
//            val target = line + delta
//            if (target < 0 || target >= promptArea.lineCount) return false
//            val col = pos - promptArea.getLineStartOffset(line)
//            val targetStart = promptArea.getLineStartOffset(target)
//            val targetEnd = (promptArea.getLineEndOffset(target) - 1).coerceAtLeast(targetStart)
//            promptArea.caretPosition = minOf(targetStart + col, targetEnd)
//            return true
//        }

        fun historyUp() {
            if (historyIndex == 0) return  // oldest entry reached: no wrap
            if (historyIndex == GenerateCodeState.promptHistory.size) savedDraft = promptArea.text
            showHistoryEntry(historyIndex - 1)
        }

        fun historyDown() {
            if (historyIndex == GenerateCodeState.promptHistory.size) return  // current input reached: no wrap
            showHistoryEntry(historyIndex + 1)
        }

        object : DumbAwareAction() {
            override fun actionPerformed(e: AnActionEvent) = historyUp()
        }.registerCustomShortcutSet(CustomShortcutSet(KeyStroke.getKeyStroke(KeyEvent.VK_UP, 0)), promptArea)
        object : DumbAwareAction() {
            override fun actionPerformed(e: AnActionEvent) = historyDown()
        }.registerCustomShortcutSet(CustomShortcutSet(KeyStroke.getKeyStroke(KeyEvent.VK_DOWN, 0)), promptArea)

        // Component-local shortcuts win over editor actions (EditorEnter / EditorEscape)
        object : DumbAwareAction() {
            override fun actionPerformed(e: AnActionEvent) = submit()
        }.registerCustomShortcutSet(CustomShortcutSet(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0)), promptArea)
        // Shift+Enter must insert a newline, never submit. Registered explicitly so
        // the plain-Enter shortcut above or an IDE keymap action can't swallow it;
        // replaceSelection handles both caret insert and replacing a selection.
        object : DumbAwareAction() {
            override fun actionPerformed(e: AnActionEvent) = promptArea.replaceSelection("\n")
        }.registerCustomShortcutSet(
            CustomShortcutSet(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, KeyEvent.SHIFT_DOWN_MASK)),
            promptArea
        )

        // DELETE edits the prompt (removes the selection or the next character);
        // without this the IDE dispatcher routes Delete to the editor's
        // EditorDelete action instead of the prompt
        object : DumbAwareAction() {
            override fun actionPerformed(e: AnActionEvent) {
                if (promptArea.selectedText != null) {
                    promptArea.replaceSelection("")          // delete the selection
                } else runCatching {
                    promptArea.document.remove(promptArea.caretPosition, 1) // next char; no-op at end
                }
            }
        }.registerCustomShortcutSet(
            CustomShortcutSet(KeyStroke.getKeyStroke(KeyEvent.VK_DELETE, 0)),
            promptArea
        )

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
        cancelAction.registerCustomShortcutSet(escapeSet, promptArea)
        // ...or anywhere in the current editor buffer
        cancelAction.registerCustomShortcutSet(escapeSet, editor.contentComponent)
        // Remember the editor-scoped shortcut so it can be unregistered when the prompt closes
        GenerateCodeState.promptEditor = editor
        GenerateCodeState.promptCancelAction = cancelAction

        val properties = EditorEmbeddedComponentManager.Properties(
            EditorEmbeddedComponentManager.ResizePolicy.none(),
            null,          // gutter icon renderer
            true,          // relatesToPrecedingText
            true,          // showAbove the anchor line
            0,             // priority
            anchorOffset
        )

        promptArea.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = wrapper.revalidate()
            override fun removeUpdate(e: DocumentEvent) = wrapper.revalidate()
            override fun changedUpdate(e: DocumentEvent) = wrapper.revalidate()
        })

        val inlay = EditorEmbeddedComponentManager.getInstance()
            .addComponent(editor, wrapper, properties) ?: return

        GenerateCodeState.currentInlay = inlay as Inlay<*>?
        Disposer.register(inlay) { if (GenerateCodeState.currentInlay === inlay) GenerateCodeState.currentInlay = null }

        // Scroll the start of the selection into view instead of the caret: the caret
        // often sits at the selection end, so for selections taller than the screen
        // the prompt (anchored above the selection's first line) would open off-screen
        // above. Scrolling one line further up keeps the inlay above the anchor line
        // from being clipped at the top edge.
        val scrollOffset = if (anchorLine > 0) document.getLineStartOffset(anchorLine - 1) else anchorOffset
        editor.scrollingModel.scrollTo(editor.offsetToLogicalPosition(scrollOffset), ScrollType.MAKE_VISIBLE)
        IdeFocusManager.getInstance(editor.project).requestFocus(promptArea, true)
    }

    private fun generateAndApply(
        editor: EditorEx, startOffset: Int, endOffset: Int, request: String, hadSelection: Boolean,
        referenceFiles: List<VirtualFile>,
        onReason: (String) -> Unit,
        onSuccess: () -> Unit
    ) {
        val project = editor.project
        val originalText = editor.document.getText(TextRange(startOffset, endOffset))
        val fileText = editor.document.text
        val fileName = editor.virtualFile?.name ?: "untitled"
        val language = editor.virtualFile?.extension ?: ""

        show("Generating code…")

        Thread {
            val references = GenerateCodeState.readReferences(referenceFiles)
            val prompt = GenerateCodeState.buildUserPrompt(
                request, originalText, fileText, fileName, language,
                GenerateCodeState.buildReferencesBlock(references)
            )
            val rawResponse = GenerateCodeState.fetchCompletion(prompt)
            val reason = rawResponse?.let { GenerateCodeState.extractReason(it, originalText.isBlank()) }
            val result = if (reason == null) {
                rawResponse?.let { GenerateCodeState.applyUnifiedDiff(originalText, it) }
            } else null
            ApplicationManager.getApplication().invokeLater {
                if (project?.isDisposed == true) return@invokeLater
                when {
                    reason != null -> onReason(reason)
                    result?.patchedText != null -> {
                        onSuccess()
                        applyPatch(editor, startOffset, endOffset, result.patchedText, result.deletions, hadSelection, originalText)
                    }
                    else -> onReason(
                        if (rawResponse.isNullOrBlank())
                            "The request failed or returned an empty response. Try rephrasing your prompt."
                        else
                            "The response was not a valid unified diff. Try rephrasing your prompt."
                    )
                }
            }
        }.apply {
            name = "GenerateCode LLM request"
            isDaemon = true
            start()
        }
    }

    /**
     * Applies the patched text to the buffer, auto-indents only the modified lines,
     * highlights individual changed hunks, and opens an Approve/Reject review.
     */
    private fun applyPatch(
        editor: EditorEx, startOffset: Int, endOffset: Int, newText: String,
        deletions: List<GenerateCodeState.DeletedBlock>, hadSelection: Boolean, originalText: String
    ) {
        val document = editor.document
        val project = editor.project ?: return
        val comparisonManager = ComparisonManager.getInstance()

        // Find changed line ranges before formatting so we only re-indent touched lines
        val preFragments = comparisonManager.compareLines(
            originalText,
            newText,
            ComparisonPolicy.DEFAULT,
            DumbProgressIndicator.INSTANCE
        )
        if (preFragments.isEmpty()) {
            show("GenerateCode: no changes to apply")
            return
        }

        var patchMarker: RangeMarker? = null

        WriteCommandAction.runWriteCommandAction(project) {
            document.replaceString(startOffset, endOffset, newText)
            patchMarker = document.createRangeMarker(startOffset, startOffset + newText.length, true)
            val marker = patchMarker!!

            editor.selectionModel.removeSelection()

            // Commit document so CodeStyleManager sees the updated PSI tree
            PsiDocumentManager.getInstance(project).commitDocument(document)

            val baseLine = document.getLineNumber(marker.startOffset)
            val codeStyle = CodeStyleManager.getInstance(project)

            for (fragment in preFragments) {
                if (fragment.startLine2 < fragment.endLine2) {
                    val firstLine = baseLine + fragment.startLine2
                    val lastLine = (baseLine + fragment.endLine2 - 1).coerceAtMost(document.lineCount - 1)
                    for (line in firstLine..lastLine) {
                        if (line in 0 until document.lineCount) {
                            codeStyle.adjustLineIndent(document, document.getLineStartOffset(line))
                        }
                    }
                }
            }
        }

        val marker = patchMarker ?: return
        val patchStart = marker.startOffset
        val patchEnd = marker.endOffset
        val finalNewText = document.getText(TextRange(patchStart, patchEnd))

        // Re-diff against the final (re-indented) buffer text for exact highlight ranges
        val fragments = comparisonManager.compareLines(
            originalText,
            finalNewText,
            ComparisonPolicy.DEFAULT,
            DumbProgressIndicator.INSTANCE
        )

        if (fragments.isEmpty()) {
            show("GenerateCode: no effective changes")
            return
        }

        val addedAttrs = TextAttributes().apply {
            backgroundColor = JBColor(Color(0xE6FFEC), Color(0x2B4033))
            errorStripeColor = JBColor(Color(0x4CAF50), Color(0x4CAF50))
        }
        val deletedAttrs = TextAttributes().apply {
            errorStripeColor = JBColor(Color(0xF44336), Color(0xF44336))
        }

        val baseLine = document.getLineNumber(patchStart)
        val highlighters = mutableListOf<RangeHighlighter>()
        var firstChangeOffset: Int? = null

        val originalLines = originalText.removeSuffix("\n").split('\n')
        val finalNewLineCount = finalNewText.split('\n').size

        for (fragment in fragments) {
            val changeStartLine = baseLine + fragment.startLine2
            val changeEndLine = baseLine + fragment.endLine2

            if (fragment.startLine2 < fragment.endLine2) {
                val startLine = changeStartLine.coerceIn(0, (document.lineCount - 1).coerceAtLeast(0))
                val endLine = (changeEndLine - 1).coerceIn(startLine, (document.lineCount - 1).coerceAtLeast(0))
                val hlStart = maxOf(patchStart, document.getLineStartOffset(startLine))
                val hlEnd = minOf(patchEnd, document.getLineEndOffset(endLine))
                if (hlStart <= hlEnd) {
                    if (firstChangeOffset == null) firstChangeOffset = hlStart
                    highlighters += editor.markupModel.addRangeHighlighter(
                        hlStart,
                        hlEnd,
                        HighlighterLayer.SELECTION - 1,
                        addedAttrs,
                        HighlighterTargetArea.LINES_IN_RANGE
                    )
                }
            } else {
                // Pure deletion: keep the error-stripe marker...
                val delLine = changeStartLine.coerceIn(0, (document.lineCount - 1).coerceAtLeast(0))
                val offset = document.getLineStartOffset(delLine)
                if (firstChangeOffset == null) firstChangeOffset = offset
                highlighters += editor.markupModel.addRangeHighlighter(
                    offset,
                    offset,
                    HighlighterLayer.SELECTION - 1,
                    deletedAttrs,
                    HighlighterTargetArea.LINES_IN_RANGE
                )
            }
        }

        // Red ghosts for deleted lines, taken from the diff's '-' lines; line indices
        // are stable across the re-indent, unlike offsets
        for (deletion in deletions) {
            val anchorOffset = if (deletion.patchLine >= finalNewLineCount) document.textLength
            else document.getLineStartOffset((baseLine + deletion.patchLine).coerceIn(0, document.lineCount - 1))
            val properties = EditorEmbeddedComponentManager.Properties(
                EditorEmbeddedComponentManager.ResizePolicy.none(),
                null,   // gutter icon renderer
                true,   // relatesToPrecedingText
                true,   // show above the line that now follows the deleted lines
                0,      // priority
                anchorOffset
            )
            EditorEmbeddedComponentManager.getInstance()
                .addComponent(editor, DeletedLinesPanel(editor, deletion.lines), properties)
                ?.let { GenerateCodeState.reviewInlays.add(it as Inlay<*>) }
        }

        val focusOffset = firstChangeOffset ?: patchStart
        editor.caretModel.moveToOffset(focusOffset)
        editor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)

        GenerateCodeState.reviewEditor = editor
        GenerateCodeState.reviewHadSelection = hadSelection
        GenerateCodeState.reviewMarkupModel = editor.markupModel
        GenerateCodeState.reviewMarker = marker
        GenerateCodeState.reviewHighlighters.addAll(highlighters)
        GenerateCodeState.reviewOriginalText = originalText

        GenerateCodeState.showReviewBar(editor, focusOffset)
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