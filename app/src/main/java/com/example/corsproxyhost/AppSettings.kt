package com.example.corsproxyhost

import android.content.Context
import java.security.SecureRandom

class AppSettings(context: Context) {
    private val sp = context.applicationContext
        .getSharedPreferences("settings", Context.MODE_PRIVATE)

    var port: String
        get() = sp.getString(KEY_PORT, DEFAULT_PORT) ?: DEFAULT_PORT
        set(value) = sp.edit().putString(KEY_PORT, value).apply()

    var secret: String
        get() = sp.getString(KEY_SECRET, "") ?: ""
        set(value) = sp.edit().putString(KEY_SECRET, value).apply()

    var allow: String
        get() = sp.getString(KEY_ALLOW, "") ?: ""
        set(value) = sp.edit().putString(KEY_ALLOW, value).apply()

    var dns: String
        get() = sp.getString(KEY_DNS, DEFAULT_DNS) ?: DEFAULT_DNS
        set(value) = sp.edit().putString(KEY_DNS, value).apply()

    var autoStart: Boolean
        get() = sp.getBoolean(KEY_AUTO_START, false)
        set(value) = sp.edit().putBoolean(KEY_AUTO_START, value).apply()

    var shouldRun: Boolean
        get() = sp.getBoolean(KEY_SHOULD_RUN, false)
        set(value) = sp.edit().putBoolean(KEY_SHOULD_RUN, value).apply()

    var tempThreshold: Int
        get() = sp.getInt(KEY_TEMP_THRESHOLD, DEFAULT_TEMP_THRESHOLD)
        set(value) = sp.edit().putInt(KEY_TEMP_THRESHOLD, value).apply()

    var notificationPermissionAsked: Boolean
        get() = sp.getBoolean(KEY_NOTIF_ASKED, false)
        set(value) = sp.edit().putBoolean(KEY_NOTIF_ASKED, value).apply()

    var secretVisible: Boolean
        get() = sp.getBoolean(KEY_SECRET_VISIBLE, true)
        set(value) = sp.edit().putBoolean(KEY_SECRET_VISIBLE, value).apply()

    var allowScreenshots: Boolean
        get() = sp.getBoolean(KEY_ALLOW_SCREENSHOTS, false)
        set(value) = sp.edit().putBoolean(KEY_ALLOW_SCREENSHOTS, value).apply()

    var fwdEnabled: Boolean
        get() = sp.getBoolean(KEY_FWD_ENABLED, false)
        set(value) = sp.edit().putBoolean(KEY_FWD_ENABLED, value).apply()

    var fwdPort: String
        get() = sp.getString(KEY_FWD_PORT, DEFAULT_FWD_PORT) ?: DEFAULT_FWD_PORT
        set(value) = sp.edit().putString(KEY_FWD_PORT, value).apply()

    var fwdUser: String
        get() = sp.getString(KEY_FWD_USER, DEFAULT_FWD_USER) ?: DEFAULT_FWD_USER
        set(value) = sp.edit().putString(KEY_FWD_USER, value).apply()

    var fwdPass: String
        get() = sp.getString(KEY_FWD_PASS, "") ?: ""
        set(value) = sp.edit().putString(KEY_FWD_PASS, value).apply()

    /** Generates a secret on the very first launch; later launches keep the stored value. */
    fun ensureSecret() {
        if (!sp.contains(KEY_SECRET)) secret = generateSecret()
    }

    /** Generates the forward proxy password on the very first launch. */
    fun ensureFwdPassword() {
        if (!sp.contains(KEY_FWD_PASS)) fwdPass = generatePassword()
    }

    var tsEnabled: Boolean
        get() = sp.getBoolean(KEY_TS_ENABLED, false)
        set(value) = sp.edit().putBoolean(KEY_TS_ENABLED, value).apply()

    var tsHostname: String
        get() = sp.getString(KEY_TS_HOSTNAME, DEFAULT_TS_HOSTNAME) ?: DEFAULT_TS_HOSTNAME
        set(value) = sp.edit().putString(KEY_TS_HOSTNAME, value).apply()

    /** Optional one-time Tailscale auth key; cleared once the node is online. */
    var tsAuthKey: String
        get() = sp.getString(KEY_TS_AUTH_KEY, "") ?: ""
        set(value) = sp.edit().putString(KEY_TS_AUTH_KEY, value).apply()

    companion object {
        const val DEFAULT_PORT = "8080"
        const val DEFAULT_DNS = "1.1.1.1:53"
        const val DEFAULT_FWD_PORT = "3128"
        const val DEFAULT_FWD_USER = "proxy"
        const val DEFAULT_TEMP_THRESHOLD = 45
        const val DEFAULT_TS_HOSTNAME = "cors-proxy-phone"

        private const val KEY_PORT = "port"
        private const val KEY_SECRET = "secret_path"
        private const val KEY_ALLOW = "allow"
        private const val KEY_DNS = "dns"
        private const val KEY_AUTO_START = "auto_start"
        private const val KEY_SHOULD_RUN = "should_run"
        private const val KEY_TEMP_THRESHOLD = "temp_threshold"
        private const val KEY_NOTIF_ASKED = "notif_permission_asked"
        private const val KEY_SECRET_VISIBLE = "secret_visible"
        private const val KEY_ALLOW_SCREENSHOTS = "allow_screenshots"
        private const val KEY_FWD_ENABLED = "fwd_enabled"
        private const val KEY_FWD_PORT = "fwd_port"
        private const val KEY_FWD_USER = "fwd_user"
        private const val KEY_FWD_PASS = "fwd_pass"
        private const val KEY_TS_ENABLED = "ts_enabled"
        private const val KEY_TS_HOSTNAME = "ts_hostname"
        private const val KEY_TS_AUTH_KEY = "ts_auth_key"

        private const val PASSWORD_CHARS =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

        const val MIN_SECRET_LENGTH = 8
        const val MIN_PASSWORD_LENGTH = 8

        private val SECRET_REGEX = Regex("^[A-Za-z0-9_-]+$")
        private val USER_REGEX = Regex("^[A-Za-z0-9._-]+$")
        private val HOSTNAME_REGEX = Regex("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$")

        fun generateSecret(): String {
            val bytes = ByteArray(12)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }

        /** 20 random letters and digits. */
        fun generatePassword(): String {
            val random = SecureRandom()
            return buildString {
                repeat(20) { append(PASSWORD_CHARS[random.nextInt(PASSWORD_CHARS.length)]) }
            }
        }

        fun isValidSecret(value: String): Boolean =
            value.length >= MIN_SECRET_LENGTH && SECRET_REGEX.matches(value)

        /** Printable ASCII without spaces, so it is safe in an environment variable and a URL. */
        fun isPasswordChar(c: Char): Boolean = c.code in 33..126

        fun isValidPassword(value: String): Boolean =
            value.length >= MIN_PASSWORD_LENGTH && value.all { isPasswordChar(it) }

        fun isValidUser(value: String): Boolean = USER_REGEX.matches(value)

        /** A single lowercase DNS label, as used for the Tailscale machine name. */
        fun isValidTsHostname(value: String): Boolean = HOSTNAME_REGEX.matches(value)

        /** Auth keys are optional; when present they must be printable ASCII without spaces. */
        fun isValidTsAuthKey(value: String): Boolean = value.all { isPasswordChar(it) }

        /** Returns the port if it is a usable unprivileged port, otherwise null. */
        fun parsePort(value: String): Int? {
            val n = value.trim().toIntOrNull() ?: return null
            return if (n in 1024..65535) n else null
        }

        fun normalizeDns(value: String): String {
            val v = value.trim()
            return when {
                v.isEmpty() -> DEFAULT_DNS
                v.contains(':') -> v
                else -> "$v:53"
            }
        }
    }
}
