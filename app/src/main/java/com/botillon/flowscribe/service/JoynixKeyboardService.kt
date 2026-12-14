package com.botillon.flowscribe.service

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Résultat d'une écriture via le clavier JoynixScribe. */
enum class ImeResult { SUCCESS, INACTIVE, SECURE_FIELD, FAILED }

/**
 * Clavier de dictée JoynixScribe (IME).
 *
 * C'est la voie d'écriture la plus fiable et la plus instantanée : le texte
 * est commité directement dans le champ actif via [InputConnection.commitText],
 * et le partiel Gemini Live s'affiche en zone de composition
 * ([InputConnection.setComposingText]) pendant la parole. Aucun passage par
 * le presse-papiers, aucune recherche de champ par accessibilité.
 *
 * Le panneau reste minimal (Dicter/Arrêter, espace, retour, entrée, changer
 * de clavier) : pour taper au clavier, on bascule vers son clavier habituel.
 * Les champs mot de passe sont refusés.
 */
class JoynixKeyboardService : InputMethodService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile
    private var editorBound = false

    @Volatile
    private var viewShown = false

    @Volatile
    private var secureField = false

    // Zone de composition en cours (partiel Live) et son espace de liaison,
    // calculé une fois au début pour que le commit final le remplace à
    // l'identique, sans espace en double ni manquant.
    private var composingActive = false
    private var composingPrefix = ""

    private var statusView: TextView? = null
    private var dictateButton: Button? = null
    private var recordingNow = false
    private var partialNow = ""

    override fun onCreate() {
        super.onCreate()
        instance = this
        scope.launch {
            FloatingBubbleService.recordingState.collect { recording ->
                recordingNow = recording
                refreshPanel()
            }
        }
        scope.launch {
            FloatingBubbleService.partialTextState.collect { partial ->
                partialNow = partial
                refreshPanel()
            }
        }
        Log.i(TAG, "Clavier JoynixScribe créé")
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        editorBound = false
        viewShown = false
        scope.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------ cycle IME

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        editorBound = attribute != null &&
            (attribute.inputType and InputType.TYPE_MASK_CLASS) != InputType.TYPE_NULL
        secureField = attribute?.let { isSecure(it) } ?: false
        composingActive = false
        composingPrefix = ""
        refreshPanel()
    }

    override fun onFinishInput() {
        // La connexion au champ se termine : la composition provisoire ne doit
        // pas rester dans le champ (le texte final arrivera par une autre voie
        // ou pas du tout, mais jamais en double).
        clearComposingInternal()
        editorBound = false
        secureField = false
        super.onFinishInput()
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        viewShown = true
        if (info != null) secureField = isSecure(info)
        refreshPanel()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        viewShown = false
        super.onFinishInputView(finishingInput)
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    // ------------------------------------------------------------- panneau

    override fun onCreateInputView(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(COLOR_BACKGROUND)
                cornerRadii = floatArrayOf(
                    dp(24).toFloat(), dp(24).toFloat(),
                    dp(24).toFloat(), dp(24).toFloat(),
                    0f, 0f, 0f, 0f,
                )
                setStroke(dp(1), COLOR_BORDER)
            }
            setPadding(dp(16), dp(14), dp(16), dp(18))
        }

        // En-tête : point menthe, nom, bascule de clavier.
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(COLOR_MINT)
            }
            layoutParams = LinearLayout.LayoutParams(dp(9), dp(9)).apply {
                marginEnd = dp(8)
            }
        })
        header.addView(TextView(this).apply {
            text = "JoynixScribe"
            setTextColor(COLOR_TEXT)
            textSize = 15f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
            )
        })
        header.addView(smallButton("Claviers") { showInputMethodPicker() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(38),
            )
        })
        root.addView(header)

        // État / transcription partielle.
        statusView = TextView(this).apply {
            setTextColor(COLOR_LILAC)
            textSize = 14f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(10), 0, dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        root.addView(statusView)

        // Bouton principal Dicter / Arrêter.
        dictateButton = Button(this).apply {
            isAllCaps = false
            textSize = 17f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(Color.WHITE)
            stateListAnimator = null
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(58),
            )
            setOnClickListener { toggleDictation() }
        }
        root.addView(dictateButton)

        // Rangée secondaire : espace, retour arrière, entrée.
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        row.addView(smallButton("Espace") { onSpaceKey() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(50), 2.2f).apply {
                marginEnd = dp(8)
            }
        })
        row.addView(smallButton("⌫") { onBackspaceKey() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(50), 1f).apply {
                marginEnd = dp(8)
            }
            contentDescription = "Retour arrière"
        })
        row.addView(smallButton("Entrée") { onEnterKey() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(50), 1.2f)
        })
        root.addView(row)

        refreshPanel()
        return root
    }

    private fun smallButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 15f
            setTextColor(COLOR_TEXT)
            stateListAnimator = null
            background = StateListDrawable().apply {
                addState(
                    intArrayOf(android.R.attr.state_pressed),
                    roundedRect(COLOR_SURFACE_PRESSED, COLOR_VIOLET),
                )
                addState(intArrayOf(), roundedRect(COLOR_SURFACE, COLOR_BORDER))
            }
            setOnClickListener { onClick() }
        }

    private fun roundedRect(fill: Int, stroke: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(14).toFloat()
            setStroke(dp(1), stroke)
        }

    private fun refreshPanel() {
        val status = statusView ?: return
        val button = dictateButton ?: return
        when {
            secureField -> {
                status.text = "Champ sécurisé : la dictée est désactivée ici."
                button.text = "Dicter"
                button.isEnabled = false
                button.background = roundedRect(COLOR_SURFACE, COLOR_BORDER)
            }
            recordingNow -> {
                status.text = partialNow.ifBlank { "Je t'écoute… parle, le texte s'écrit en direct." }
                button.text = "■  Arrêter"
                button.isEnabled = true
                button.background = GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(COLOR_CORAL, COLOR_VIOLET),
                ).apply { cornerRadius = dp(18).toFloat() }
            }
            else -> {
                status.text = if (FloatingBubbleService.isRunning) {
                    "Touche Dicter et parle : le texte s'écrit ici, en direct."
                } else {
                    "Touche Dicter pour lancer la bulle et parler."
                }
                button.text = "●  Dicter"
                button.isEnabled = true
                button.background = GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(COLOR_VIOLET, COLOR_VIOLET_LIGHT),
                ).apply { cornerRadius = dp(18).toFloat() }
            }
        }
    }

    // -------------------------------------------------------------- actions

    private fun toggleDictation() {
        if (secureField) {
            Toast.makeText(this, "Champ sécurisé : dictée désactivée.", Toast.LENGTH_SHORT).show()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(
                this,
                "Autorise les fenêtres flottantes dans JoynixScribe pour dicter.",
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        val intent = Intent(this, FloatingBubbleService::class.java)
            .setAction(FloatingBubbleService.ACTION_TOGGLE_DICTATION)
        val started = runCatching {
            if (FloatingBubbleService.isRunning) {
                startService(intent)
            } else {
                ContextCompat.startForegroundService(this, intent)
            }
        }.isSuccess
        if (!started) {
            Toast.makeText(
                this,
                "Ouvre JoynixScribe et lance la bulle, puis réessaie.",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    private fun onSpaceKey() {
        val connection = currentInputConnection ?: return
        finishComposingInternal(connection)
        connection.commitText(" ", 1)
    }

    private fun onBackspaceKey() {
        val connection = currentInputConnection ?: return
        val selected = runCatching { connection.getSelectedText(0) }.getOrNull()
        if (!selected.isNullOrEmpty()) {
            connection.commitText("", 1)
        } else {
            connection.deleteSurroundingText(1, 0)
        }
        composingActive = false
        composingPrefix = ""
    }

    private fun onEnterKey() {
        val connection = currentInputConnection ?: return
        finishComposingInternal(connection)
        val action = (currentInputEditorInfo?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
        val handled = if (action != EditorInfo.IME_ACTION_NONE &&
            action != EditorInfo.IME_ACTION_UNSPECIFIED
        ) {
            runCatching { connection.performEditorAction(action) }.getOrDefault(false)
        } else {
            false
        }
        if (!handled) connection.commitText("\n", 1)
    }

    private fun showInputMethodPicker() {
        runCatching {
            val manager = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            manager.showInputMethodPicker()
        }
    }

    // ------------------------------------------- écriture (appelée en Main)

    internal fun commitInternal(text: String, autoSpace: Boolean): ImeResult {
        if (!editorBound) return ImeResult.INACTIVE
        if (secureField) return ImeResult.SECURE_FIELD
        val connection = currentInputConnection ?: return ImeResult.INACTIVE
        val toCommit = if (composingActive) {
            // commitText remplace la zone de composition : on réutilise
            // l'espace de liaison calculé à son ouverture.
            composingPrefix + text
        } else {
            TextInserter.decorate(text, charBeforeCursor(connection), autoSpace)
        }
        val ok = runCatching { connection.commitText(toCommit, 1) }.getOrDefault(false)
        composingActive = false
        composingPrefix = ""
        return if (ok) ImeResult.SUCCESS else ImeResult.FAILED
    }

    internal fun setComposingInternal(text: String, autoSpace: Boolean): ImeResult {
        if (!editorBound || !viewShown) return ImeResult.INACTIVE
        if (secureField) return ImeResult.SECURE_FIELD
        val connection = currentInputConnection ?: return ImeResult.INACTIVE
        if (!composingActive) {
            val decorated = TextInserter.decorate(text, charBeforeCursor(connection), autoSpace)
            composingPrefix = decorated.removeSuffix(text)
            composingActive = true
        }
        val ok = runCatching {
            connection.setComposingText(composingPrefix + text, 1)
        }.getOrDefault(false)
        if (!ok) {
            composingActive = false
            composingPrefix = ""
            return ImeResult.FAILED
        }
        return ImeResult.SUCCESS
    }

    internal fun clearComposingInternal() {
        if (!composingActive) return
        val connection = currentInputConnection
        if (connection != null) {
            // Remplacer la composition par du vide la retire du champ.
            runCatching { connection.commitText("", 1) }
        }
        composingActive = false
        composingPrefix = ""
    }

    internal fun finishComposingInternal(connection: InputConnection? = currentInputConnection) {
        if (!composingActive) return
        if (connection != null) {
            runCatching { connection.finishComposingText() }
        }
        composingActive = false
        composingPrefix = ""
    }

    private fun charBeforeCursor(connection: InputConnection): Char? =
        runCatching { connection.getTextBeforeCursor(1, 0) }.getOrNull()
            ?.lastOrNull()

    private fun isSecure(info: EditorInfo): Boolean {
        val variation = info.inputType and InputType.TYPE_MASK_VARIATION
        val inputClass = info.inputType and InputType.TYPE_MASK_CLASS
        return when (inputClass) {
            InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            InputType.TYPE_CLASS_NUMBER ->
                variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val TAG = "FlowScribeIme"

        // Identité visuelle JoynixScribe (même que la bulle et l'app).
        private val COLOR_BACKGROUND = Color.parseColor("#0B0B12")
        private val COLOR_SURFACE = Color.parseColor("#171724")
        private val COLOR_SURFACE_PRESSED = Color.parseColor("#23233A")
        private val COLOR_BORDER = Color.parseColor("#2A2A40")
        private val COLOR_VIOLET = Color.parseColor("#7C5CFF")
        private val COLOR_VIOLET_LIGHT = Color.parseColor("#9E86FF")
        private val COLOR_LILAC = Color.parseColor("#C4B5FD")
        private val COLOR_MINT = Color.parseColor("#7DE2D1")
        private val COLOR_CORAL = Color.parseColor("#FF6B57")
        private val COLOR_TEXT = Color.parseColor("#EDEBFF")

        @Volatile
        var instance: JoynixKeyboardService? = null
            private set

        /** Un champ de texte est lié au clavier (et n'est pas un mot de passe). */
        val isActive: Boolean
            get() = instance?.let { it.editorBound && !it.secureField } ?: false

        val isSecureField: Boolean get() = instance?.secureField ?: false

        /**
         * Écrit le texte final au curseur. À appeler depuis le thread
         * principal ; depuis un autre thread, l'écriture est postée et le
         * résultat supposé positif (tous les appelants internes sont en Main).
         */
        fun commit(text: String, autoSpace: Boolean = true): ImeResult {
            val service = instance ?: return ImeResult.INACTIVE
            if (Looper.myLooper() != Looper.getMainLooper()) {
                Handler(Looper.getMainLooper()).post { service.commitInternal(text, autoSpace) }
                return if (service.editorBound) ImeResult.SUCCESS else ImeResult.INACTIVE
            }
            return service.commitInternal(text, autoSpace)
        }

        /** Affiche le partiel en zone de composition (remplacé par le final). */
        fun setComposing(text: String, autoSpace: Boolean = true): ImeResult {
            val service = instance ?: return ImeResult.INACTIVE
            if (Looper.myLooper() != Looper.getMainLooper()) {
                Handler(Looper.getMainLooper()).post {
                    service.setComposingInternal(text, autoSpace)
                }
                return ImeResult.SUCCESS
            }
            return service.setComposingInternal(text, autoSpace)
        }

        /** Retire la composition provisoire sans rien insérer. */
        fun clearComposing() {
            val service = instance ?: return
            if (Looper.myLooper() != Looper.getMainLooper()) {
                Handler(Looper.getMainLooper()).post { service.clearComposingInternal() }
            } else {
                service.clearComposingInternal()
            }
        }

        /** Valide la composition en cours telle quelle. */
        fun finishComposing() {
            val service = instance ?: return
            if (Looper.myLooper() != Looper.getMainLooper()) {
                Handler(Looper.getMainLooper()).post { service.finishComposingInternal() }
            } else {
                service.finishComposingInternal()
            }
        }
    }
}
