package com.botillon.flowscribe.service

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.botillon.flowscribe.data.InsertMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Service d'accessibilité d'insertion : il ne lit rien en continu et ne stocke
 * aucun contenu. Il suit uniquement quel champ est focalisé (événements de
 * focus / sélection), puis écrit la dictée dans CE champ — jamais dans le
 * premier champ éditable venu, qui était la cause principale des insertions
 * « dans le vide » des versions précédentes.
 *
 * Voie principale recommandée en 3.0.0 : le clavier JoynixScribe
 * ([JoynixKeyboardService]). Ce service reste la voie sans changement de
 * clavier, et le repli automatique quand le clavier n'est pas actif.
 */
class DictationAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingClipboardRestore: Runnable? = null

    /** Dernier champ éditable focalisé, suivi via les événements. */
    @Volatile
    private var lastFocusedField: AccessibilityNodeInfo? = null

    @Volatile
    private var lastFocusedPackage: String? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "Service d'accessibilité connecté")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED,
            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED,
            -> {
                event.packageName?.let { lastPackage = it.toString() }
                // On ne retient que le champ réellement focalisé : c'est lui
                // qui recevra le texte, même si le focus bouge pendant que la
                // transcription est en cours.
                val source = runCatching { event.source }.getOrNull()
                if (source != null && source.isEditable && !isSecure(source)) {
                    lastFocusedField = source
                    lastFocusedPackage = source.packageName?.toString()
                        ?: event.packageName?.toString()
                }
            }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                event.packageName?.let { pkg ->
                    val name = pkg.toString()
                    if (name != packageName) lastPackage = name
                }
            }
        }
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        pendingClipboardRestore?.let { mainHandler.removeCallbacks(it) }
        pendingClipboardRestore = null
        lastFocusedField = null
        if (instance === this) instance = null
        super.onDestroy()
    }

    /**
     * Écrit [text] au curseur du champ focalisé.
     * [mode] : SET_TEXT = écriture directe seule, PASTE = collage seul,
     * AUTO = écriture directe puis collage si refus.
     */
    suspend fun insertAtCursor(
        text: String,
        mode: InsertMode,
        autoSpace: Boolean = true,
    ): InsertionResult {
        if (text.isBlank()) return InsertionResult.Failed("Texte vide")
        return withContext(Dispatchers.Main.immediate) {
            runCatching { performInsert(text, mode, autoSpace) }
                .getOrElse { InsertionResult.Failed(it.message ?: "Insertion impossible") }
        }
    }

    private suspend fun performInsert(
        text: String,
        mode: InsertMode,
        autoSpace: Boolean,
    ): InsertionResult {
        val node = findFocusedEditable() ?: return InsertionResult.NoField
        if (isSecure(node)) return InsertionResult.SecureField

        if (mode == InsertMode.AUTO || mode == InsertMode.SET_TEXT) {
            // Deux tentatives : la seconde re-localise le champ (le focus a pu
            // bouger, ou le premier refresh était périmé) avant de réécrire.
            var current: AccessibilityNodeInfo? = node
            repeat(2) { attempt ->
                val target = current ?: return@repeat
                if (isSecure(target)) return InsertionResult.SecureField
                val plan = planInsertion(target, text, autoSpace)
                when (setText(target, plan)) {
                    SetTextOutcome.APPLIED ->
                        return InsertionResult.Success("champ", plan.insertion.length)
                    SetTextOutcome.ALREADY_THERE ->
                        return InsertionResult.Success("champ", plan.insertion.length)
                    SetTextOutcome.REFUSED -> Unit
                }
                if (attempt == 0) {
                    delay(90)
                    current = findFocusedEditable()
                    // Si le champ re-localisé contient déjà le texte, la
                    // première écriture avait en fait réussi : ne surtout pas
                    // coller par-dessus (doublon).
                    val relocated = current
                    if (relocated != null && fieldContains(relocated, plan.insertion)) {
                        return InsertionResult.Success("champ", plan.insertion.length)
                    }
                }
            }
            if (mode == InsertMode.SET_TEXT) {
                return InsertionResult.Failed("Ce champ refuse l'écriture directe")
            }
        }

        // Collage : on recalcule le plan sur le champ actuel pour décorer
        // l'espace selon le contenu réel au moment du collage.
        val pasteNode = findFocusedEditable() ?: return InsertionResult.NoField
        if (isSecure(pasteNode)) return InsertionResult.SecureField
        val pastePlan = planInsertion(pasteNode, text, autoSpace)
        if (pastePlan.existing.isNotEmpty() && fieldContains(pasteNode, pastePlan.insertion)) {
            // Déjà présent (écriture directe réussie mais non confirmée).
            return InsertionResult.Success("champ", pastePlan.insertion.length)
        }
        return if (paste(pasteNode, pastePlan.insertion)) {
            InsertionResult.Success("collage", pastePlan.insertion.length)
        } else {
            InsertionResult.Failed("Ce champ refuse l'insertion")
        }
    }

    private data class InsertionPlan(
        val existing: String,
        val insertion: String,
        val newText: String,
        val cursor: Int,
    )

    private fun planInsertion(
        node: AccessibilityNodeInfo,
        text: String,
        autoSpace: Boolean,
    ): InsertionPlan {
        // Discord, Google et beaucoup de champs Compose exposent le placeholder
        // (« Envoyer un message à User », « Recherche Google ») dans text/hintText.
        // Le prendre pour du contenu existant collait le texte après le placeholder.
        val existing = readFieldText(node)
        val selectionStart = node.textSelectionStart
        val selectionEnd = node.textSelectionEnd
        val start = if (selectionStart in 0..existing.length) selectionStart else existing.length
        val end = if (selectionEnd in start..existing.length) selectionEnd else start

        val prefix = existing.substring(0, start)
        val suffix = existing.substring(end)
        val insertion = decorate(text, prefix, autoSpace)
        return InsertionPlan(
            existing = existing,
            insertion = insertion,
            newText = prefix + insertion + suffix,
            cursor = prefix.length + insertion.length,
        )
    }

    private enum class SetTextOutcome { APPLIED, ALREADY_THERE, REFUSED }

    /**
     * ACTION_SET_TEXT avec vérification tolérante : beaucoup d'apps
     * transforment le texte (majuscule, espace final, autocorrection) ou
     * renvoient un refresh périmé. Exiger l'égalité stricte faisait échouer
     * des écritures pourtant réussies, puis le collage créait des doublons.
     */
    private suspend fun setText(node: AccessibilityNodeInfo, plan: InsertionPlan): SetTextOutcome {
        // Pas de contrôle « déjà présent » avant d'écrire : dicter deux fois
        // la même phrase doit l'insérer deux fois. La protection anti-doublon
        // ne s'applique qu'après un échec d'écriture (voir performInsert).
        runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, plan.newText)
        }
        val applied = runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }
            .getOrDefault(false)
        if (!applied) return SetTextOutcome.REFUSED

        // Laisser l'app appliquer le changement avant de relire le champ.
        delay(60)
        runCatching { node.refresh() }
        val current = readFieldText(node)
        val ok = when {
            current == plan.newText -> true
            // L'app a transformé le texte mais notre insertion y est.
            containsNormalized(current, plan.insertion) -> true
            // Le contenu a changé sans contenir littéralement l'insertion
            // (autocorrection agressive) : considérer comme appliqué plutôt
            // que risquer un doublon par collage.
            current.isNotEmpty() && current != plan.existing -> true
            else -> false
        }
        if (!ok) return SetTextOutcome.REFUSED

        val selection = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, plan.cursor)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, plan.cursor)
        }
        runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selection) }
        return SetTextOutcome.APPLIED
    }

    /**
     * Collage via le presse-papiers, avec restauration DIFFÉRÉE de l'ancien
     * contenu : restaurer immédiatement créait une course où l'app cible
     * collait l'ancien contenu (ou rien), d'où l'impression que « le texte
     * reste dans le presse-papiers mais ne s'écrit pas ».
     */
    private suspend fun paste(node: AccessibilityNodeInfo, text: String): Boolean {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return false
        val previous = runCatching {
            if (clipboard.hasPrimaryClip()) {
                val clip = clipboard.primaryClip
                if (clip != null && clip.itemCount > 0) {
                    clip.getItemAt(0).coerceToText(this)?.toString()
                } else {
                    null
                }
            } else {
                null
            }
        }.getOrNull()

        // Une restauration encore en attente d'un collage précédent ne doit
        // pas écraser celui-ci.
        pendingClipboardRestore?.let { mainHandler.removeCallbacks(it) }
        pendingClipboardRestore = null

        clipboard.setPrimaryClip(ClipData.newPlainText("JoynixScribe", text))
        runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        var pasted = runCatching { node.performAction(AccessibilityNodeInfo.ACTION_PASTE) }
            .getOrDefault(false)
        if (!pasted) {
            delay(80)
            runCatching { node.refresh() }
            pasted = runCatching { node.performAction(AccessibilityNodeInfo.ACTION_PASTE) }
                .getOrDefault(false)
        }

        if (pasted) {
            delay(60)
            runCatching { node.refresh() }
            // ACTION_PASTE accepté mais champ inchangé : certaines apps
            // collent de façon asynchrone, on fait confiance à l'action
            // plutôt que de recopier par-dessus.
            if (!fieldContains(node, text)) {
                Log.i(TAG, "Collage accepté, contenu non confirmé immédiatement")
            }
        }

        // Restauration différée (~700 ms), uniquement si le presse-papiers
        // contient toujours notre texte (l'utilisateur a pu copier autre
        // chose entre-temps : ne pas l'écraser).
        val restore = Runnable {
            runCatching {
                val currentClip = clipboard.primaryClip
                val currentText = if (currentClip != null && currentClip.itemCount > 0) {
                    currentClip.getItemAt(0).coerceToText(this)?.toString()
                } else {
                    null
                }
                if (currentText == text) {
                    if (previous != null && previous != text) {
                        clipboard.setPrimaryClip(ClipData.newPlainText("", previous))
                    } else if (previous == null) {
                        clipboard.clearPrimaryClip()
                    }
                }
            }
            pendingClipboardRestore = null
        }
        pendingClipboardRestore = restore
        mainHandler.postDelayed(restore, CLIPBOARD_RESTORE_DELAY_MS)
        return pasted
    }

    private fun fieldContains(node: AccessibilityNodeInfo, insertion: String): Boolean {
        val current = readFieldText(node)
        return current.isNotEmpty() && containsNormalized(current, insertion)
    }

    /** Contenance tolérante : espaces insécables et espaces multiples neutralisés. */
    private fun containsNormalized(haystack: String, needle: String): Boolean {
        val core = needle.trim()
        if (core.isEmpty()) return false
        if (haystack.contains(core)) return true
        fun normalize(value: String): String = value
            .replace('\u00A0', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
        val normalizedCore = normalize(core)
        return normalizedCore.isNotEmpty() && normalize(haystack).contains(normalizedCore)
    }

    private fun decorate(text: String, prefix: String, autoSpace: Boolean): String {
        if (!autoSpace || prefix.isEmpty()) return text
        val last = prefix.last()
        val firstInserted = text.firstOrNull() ?: return text
        val needsSpace = !last.isWhitespace() && last !in "([{«\\\"'" &&
            firstInserted !in ".,;:!?…)]}»\\\"'"
        return if (needsSpace) " $text" else text
    }

    private fun isSecure(node: AccessibilityNodeInfo): Boolean {
        if (node.isPassword) return true
        val variation = node.inputType and InputType.TYPE_MASK_VARIATION
        return variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
            variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
    }

    /**
     * Texte réellement saisi dans le champ. Un placeholder n'est pas du contenu :
     * on le neutralise via hintText, les extras Compose et, en dernier recours,
     * contentDescription quand le champ est focalisé et vide.
     */
    private fun readFieldText(node: AccessibilityNodeInfo): String {
        val raw = node.text?.toString().orEmpty()
        if (raw.isEmpty()) return ""
        val hint = hintOf(node)
        if (hint != null && raw.trim().equals(hint, ignoreCase = true)) return ""
        val description = node.contentDescription?.toString()?.trim()
        if (!description.isNullOrEmpty() &&
            raw.trim().equals(description, ignoreCase = true) &&
            node.isFocused &&
            (node.textSelectionStart <= 0 && node.textSelectionEnd <= 0)
        ) {
            return ""
        }
        return raw
    }

    private fun hintOf(node: AccessibilityNodeInfo): String? {
        val hint = node.hintText?.toString()?.trim()
        if (!hint.isNullOrEmpty()) return hint
        return runCatching {
            node.extras?.getCharSequence("AccessibilityNodeInfo.hint")?.toString()?.trim()
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    /** Nom lisible + package de l'application réellement au premier plan. */
    fun currentAppContext(): Pair<String, String>? {
        val pkg = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
            ?.takeIf { it.isNotBlank() && it != packageName }
            ?: lastPackage?.takeIf { it.isNotBlank() && it != packageName }
            ?: return null
        val label = runCatching {
            @Suppress("DEPRECATION")
            val info = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(info).toString()
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: pkg
        return label to pkg
    }

    /**
     * Localise le champ éditable FOCALISÉ, et lui seul :
     * 1. focus d'entrée de la fenêtre active (et des autres fenêtres),
     * 2. recherche bornée d'un nœud éditable focalisé / accessibility-focused,
     * 3. dernier champ focalisé suivi par événements, si l'app au premier
     *    plan est toujours la même.
     * Aucun repli sur « le premier champ éditable visible ».
     */
    private fun findFocusedEditable(): AccessibilityNodeInfo? {
        val roots = mutableListOf<AccessibilityNodeInfo>()
        rootInActiveWindow?.let { roots.add(it) }
        runCatching {
            windows.forEach { window ->
                window.root?.let { root ->
                    if (roots.none { it.windowId == root.windowId }) roots.add(root)
                }
            }
        }

        for (root in roots) {
            val focused = runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }
                .getOrNull()
            if (focused != null) {
                editableSelfOrAncestor(focused)?.let { return it }
                // Le focus d'entrée est sur un conteneur (Compose) : chercher
                // le champ focalisé dans son sous-arbre.
                findFocusedInSubtree(focused, Budget())?.let { return it }
            }
        }
        for (root in roots) {
            findFocusedInSubtree(root, Budget())?.let { return it }
        }

        // Dernier champ focalisé connu : utile quand le focus a bougé vers
        // un bouton (envoyer) pendant la transcription. On exige la même app
        // au premier plan pour ne jamais écrire dans une autre application.
        val remembered = lastFocusedField
        if (remembered != null) {
            val activePackage = runCatching { rootInActiveWindow?.packageName?.toString() }
                .getOrNull()
            val sameApp = activePackage == null || lastFocusedPackage == null ||
                activePackage == lastFocusedPackage
            if (sameApp && runCatching { remembered.refresh() }.getOrDefault(false) &&
                remembered.isEditable && remembered.isVisibleToUser
            ) {
                return remembered
            }
        }
        return null
    }

    private fun editableSelfOrAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        var hops = 0
        while (current != null && hops <= 4) {
            if (current.isEditable && current.isVisibleToUser) return current
            current = runCatching { current.parent }.getOrNull()
            hops++
        }
        return null
    }

    /** Budget de visite pour borner la recherche récursive. */
    private class Budget(var remaining: Int = 600)

    private fun findFocusedInSubtree(
        node: AccessibilityNodeInfo,
        budget: Budget,
        depth: Int = 0,
    ): AccessibilityNodeInfo? {
        if (depth > 24 || budget.remaining-- <= 0) return null
        if (node.isEditable && node.isVisibleToUser &&
            (node.isFocused || node.isAccessibilityFocused)
        ) {
            return node
        }
        for (index in 0 until minOf(node.childCount, 32)) {
            val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
            findFocusedInSubtree(child, budget, depth + 1)?.let { return it }
        }
        return null
    }

    companion object {
        private const val TAG = "FlowScribeA11y"
        private const val CLIPBOARD_RESTORE_DELAY_MS = 700L

        @Volatile
        var instance: DictationAccessibilityService? = null
            private set

        @Volatile
        var lastPackage: String? = null
            private set

        val isConnected: Boolean get() = instance != null
    }
}

sealed interface InsertionResult {
    data class Success(val method: String, val chars: Int) : InsertionResult
    data object NoService : InsertionResult
    data object NoField : InsertionResult
    data object SecureField : InsertionResult
    data class Failed(val reason: String) : InsertionResult
}
