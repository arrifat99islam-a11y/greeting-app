package app.jannat.core

import android.content.Context
import androidx.core.content.edit
import java.security.SecureRandom
import java.util.UUID

/**
 * Tiny synchronous store. The Host code is generated once and stays unchanged until the user
 * explicitly restarts the session (see [Codes] and HostService.ACTION_RESTART).
 */
class Prefs(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences("jannat", Context.MODE_PRIVATE)

    var hostCode: String?
        get() = sp.getString("hostCode", null)
        set(value) = sp.edit { if (value == null) remove("hostCode") else putString("hostCode", value) }

    /** True from the moment "Host" is tapped until the session is explicitly restarted/ended. */
    var hostActive: Boolean
        get() = sp.getBoolean("hostActive", false)
        set(value) = sp.edit { putBoolean("hostActive", value) }

    var lastViewerCode: String
        get() = sp.getString("lastViewerCode", "").orEmpty()
        set(value) = sp.edit { putString("lastViewerCode", value) }

    /** True while a viewer session is open, so reopening the app re-pairs automatically. */
    var viewerActive: Boolean
        get() = sp.getBoolean("viewerActive", false)
        set(value) = sp.edit { putBoolean("viewerActive", value) }

    val hostPeerId: String
        get() = stablePeerId("hostPeerId", "host")

    val viewerPeerId: String
        get() = stablePeerId("viewerPeerId", "view")

    fun resetHostPeerId() = sp.edit { remove("hostPeerId") }

    private fun stablePeerId(key: String, prefix: String): String {
        sp.getString(key, null)?.let { return it }
        val id = Codes.newPeerId(prefix)
        sp.edit { putString(key, id) }
        return id
    }
}

object Codes {
    /** No I, L, O, 0, 1: codes are read aloud and typed by hand. */
    const val ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
    const val LENGTH = 8

    private val random = SecureRandom()

    fun generate(): String = buildString(LENGTH) {
        repeat(LENGTH) { append(ALPHABET[random.nextInt(ALPHABET.length)]) }
    }

    fun normalize(raw: String): String = raw.uppercase().filter { it in ALPHABET }.take(LENGTH)

    fun isValid(raw: String): Boolean = normalize(raw).length == LENGTH

    fun pretty(code: String): String = code.chunked(4).joinToString("-")

    fun newPeerId(prefix: String): String = prefix + "_" + UUID.randomUUID().toString().replace("-", "")
}
