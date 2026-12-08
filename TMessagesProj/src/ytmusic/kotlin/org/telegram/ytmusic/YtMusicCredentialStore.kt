package org.telegram.ytmusic

import android.content.Context
import android.os.Build
import android.security.KeyPairGeneratorSpec
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.system.Os
import android.util.Base64
import org.json.JSONObject
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.FileLog
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.Key
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Date
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.security.auth.x500.X500Principal

internal data class YtMusicCredentials(
    val cookie: String,
    val visitorData: String? = null,
    val dataSyncId: String? = null,
    val delegatedSessionId: String? = null,
    val authUser: String = "0",
    val displayName: String? = null,
    val avatarUrl: String? = null,
) {
    val isValid: Boolean
        get() = cookie.isNotBlank() && (
            YtMusicCredentialStore.extractCookieValue(cookie, "SAPISID") != null ||
                YtMusicCredentialStore.extractCookieValue(cookie, "__Secure-3PAPISID") != null
            )
}

/**
 * Per-Telegram-account-slot encrypted credential storage modeled on GramWalletStorage.
 * Stores AES/GCM/NoPadding ciphertext in getNoBackupFilesDir()/ytmusic/account_<slot>.enc
 * with AAD bound to the Telegram account slot. Never logs cookies or tokens.
 */
internal object YtMusicCredentialStore {

    private const val DIR_NAME = "ytmusic"
    private const val ALIAS_PREFIX = "ytmusic_creds_v1_slot_"
    private const val VERSION = 1
    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<Runnable>()
    private val memoryCache = HashMap<Int, YtMusicCredentials?>()
    private val loadedSlots = HashSet<Int>()

    fun addChangeListener(listener: Runnable) {
        listeners.addIfAbsent(listener)
    }

    fun removeChangeListener(listener: Runnable) {
        listeners.remove(listener)
    }

    private fun notifyChanged() {
        for (listener in listeners) {
            listener.run()
        }
    }

    fun hasCredentials(account: Int): Boolean = load(account)?.isValid == true

    fun load(account: Int): YtMusicCredentials? {
        synchronized(lock) {
            if (loadedSlots.contains(account)) {
                return memoryCache[account]
            }
            val file = accountFile(account)
            if (!file.exists()) {
                memoryCache[account] = null
                loadedSlots.add(account)
                return null
            }
            val loaded = try {
                val raw = readBytes(file)
                val envelope = JSONObject(String(raw, StandardCharsets.UTF_8))
                if (envelope.optInt("v", 0) != VERSION) return null
                val alias = envelope.getString("alias")
                val expectedAlias = keyAlias(account)
                if (alias != expectedAlias) return null

                val secretKey = loadKey(alias, envelope) ?: return null
                val iv = Base64.decode(envelope.getString("iv"), Base64.NO_WRAP)
                val ciphertext = Base64.decode(envelope.getString("ct"), Base64.NO_WRAP)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
                cipher.updateAAD(aad(account))
                val plain = cipher.doFinal(ciphertext)
                val json = try {
                    JSONObject(String(plain, StandardCharsets.UTF_8))
                } finally {
                    plain.fill(0)
                }
                val creds = YtMusicCredentials(
                    cookie = json.optString("cookie", ""),
                    visitorData = json.optString("visitorData", "").takeIf { it.isNotBlank() },
                    dataSyncId = json.optString("dataSyncId", "").takeIf { it.isNotBlank() },
                    delegatedSessionId = json.optString("delegatedSessionId", "").takeIf { it.isNotBlank() },
                    authUser = json.optString("authUser", "0").ifBlank { "0" },
                    displayName = json.optString("displayName", "").takeIf { it.isNotBlank() },
                    avatarUrl = json.optString("avatarUrl", "").takeIf { it.isNotBlank() },
                )
                if (creds.isValid) creds else null
            } catch (e: Exception) {
                FileLog.e("YtMusicCredentialStore load failed for slot $account", e)
                null
            }
            memoryCache[account] = loaded
            loadedSlots.add(account)
            return loaded
        }
    }

    fun save(account: Int, creds: YtMusicCredentials): Boolean {
        if (!creds.isValid) return false
        val saved = synchronized(lock) {
            saveLocked(account, creds)
        }
        if (saved) {
            notifyChanged()
        }
        return saved
    }

    fun updateDelegatedSession(account: Int, delegatedSessionId: String?, displayName: String? = null, avatarUrl: String? = null): Boolean {
        val saved = synchronized(lock) {
            val existing = load(account) ?: return@synchronized false
            saveLocked(
                account,
                existing.copy(
                    delegatedSessionId = delegatedSessionId?.takeIf { it.isNotBlank() },
                    displayName = displayName?.takeIf { it.isNotBlank() } ?: existing.displayName,
                    avatarUrl = avatarUrl?.takeIf { it.isNotBlank() } ?: existing.avatarUrl,
                ),
            )
        }
        if (saved) {
            notifyChanged()
        }
        return saved
    }

    private fun saveLocked(account: Int, creds: YtMusicCredentials): Boolean {
        return try {
            val context = ApplicationLoader.applicationContext
            val dir = storageDir(context)
            if (!dir.exists() && !dir.mkdirs()) {
                return false
            }
            val alias = keyAlias(account)
            val envelope = JSONObject().put("v", VERSION).put("alias", alias)
            val secretKey = generateOrGetKey(context, alias, envelope)

            val payload = JSONObject().apply {
                put("cookie", creds.cookie)
                creds.visitorData?.let { put("visitorData", it) }
                creds.dataSyncId?.let { put("dataSyncId", it) }
                creds.delegatedSessionId?.let { put("delegatedSessionId", it) }
                put("authUser", creds.authUser.ifBlank { "0" })
                creds.displayName?.let { put("displayName", it) }
                creds.avatarUrl?.let { put("avatarUrl", it) }
            }

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            cipher.updateAAD(aad(account))
            val plainBytes = payload.toString().toByteArray(StandardCharsets.UTF_8)
            val ct = try {
                cipher.doFinal(plainBytes)
            } finally {
                plainBytes.fill(0)
            }
            envelope.put("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            envelope.put("ct", Base64.encodeToString(ct, Base64.NO_WRAP))

            val target = accountFile(account)
            val staging = File(dir, "account_$account.tmp")
            FileOutputStream(staging).use { out ->
                out.write(envelope.toString().toByteArray(StandardCharsets.UTF_8))
                out.fd.sync()
            }
            if (Build.VERSION.SDK_INT >= 21) {
                try {
                    Os.rename(staging.absolutePath, target.absolutePath)
                } catch (_: Throwable) {
                    if (!staging.renameTo(target)) {
                        staging.delete()
                        return false
                    }
                }
            } else if (!staging.renameTo(target)) {
                staging.delete()
                return false
            }
            memoryCache[account] = creds
            loadedSlots.add(account)
            true
        } catch (e: Exception) {
            FileLog.e("YtMusicCredentialStore save failed for slot $account", e)
            false
        }
    }

    fun wipe(account: Int) {
        synchronized(lock) {
            memoryCache[account] = null
            loadedSlots.add(account)
            try {
                accountFile(account).delete()
                File(storageDir(ApplicationLoader.applicationContext), "account_$account.tmp").delete()
                val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                val alias = keyAlias(account)
                if (ks.containsAlias(alias)) {
                    ks.deleteEntry(alias)
                }
            } catch (e: Exception) {
                FileLog.e("YtMusicCredentialStore wipe failed for slot $account", e)
            }
        }
        notifyChanged()
    }

    fun extractCookieValue(cookieHeader: String, name: String): String? {
        if (cookieHeader.isBlank()) return null
        val parts = cookieHeader.split(';')
        for (part in parts) {
            val idx = part.indexOf('=')
            if (idx <= 0) continue
            val k = part.substring(0, idx).trim()
            if (k == name) {
                val v = part.substring(idx + 1).trim()
                if (v.isNotEmpty()) return v
            }
        }
        return null
    }

    fun normalizeCookieString(raw: String): String {
        val cleaned = raw.replace("\r", "").replace("\n", "").trim()
        val withoutPrefix = if (cleaned.startsWith("cookie:", ignoreCase = true)) {
            cleaned.substring(7).trim()
        } else {
            cleaned
        }
        val map = LinkedHashMap<String, String>()
        for (part in withoutPrefix.split(';')) {
            val idx = part.indexOf('=')
            if (idx <= 0) continue
            val k = part.substring(0, idx).trim()
            val v = part.substring(idx + 1).trim()
            if (k.isNotEmpty() && v.isNotEmpty()) {
                map[k] = v
            }
        }
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun storageDir(context: Context): File = File(context.noBackupFilesDir, DIR_NAME)

    private fun accountFile(account: Int): File =
        File(storageDir(ApplicationLoader.applicationContext), "account_$account.enc")

    private fun keyAlias(account: Int): String = "$ALIAS_PREFIX$account"

    private fun aad(account: Int): ByteArray =
        "ytmusic_account_v1:$account".toByteArray(StandardCharsets.UTF_8)

    private fun readBytes(file: File): ByteArray =
        FileInputStream(file).use { it.readBytes() }

    private fun loadKey(alias: String, envelope: JSONObject): SecretKey? {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key: Key = ks.getKey(alias, null) ?: return null
        if (envelope.has("wrappedKey")) {
            val wrapper = Cipher.getInstance("RSA/ECB/PKCS1Padding")
            wrapper.init(Cipher.DECRYPT_MODE, key)
            val raw = wrapper.doFinal(Base64.decode(envelope.getString("wrappedKey"), Base64.NO_WRAP))
            return SecretKeySpec(raw, "AES")
        }
        return key as? SecretKey
    }

    private fun generateOrGetKey(context: Context, alias: String, envelope: JSONObject): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (Build.VERSION.SDK_INT >= 23) {
            val existing = ks.getKey(alias, null) as? SecretKey
            if (existing != null) return existing
            val spec = KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
            val generator = KeyGenerator.getInstance("AES", "AndroidKeyStore")
            generator.init(spec)
            return generator.generateKey()
        } else {
            val existingKey = ks.getKey(alias, null)
            if (existingKey == null) {
                val generator = KeyPairGenerator.getInstance("RSA", "AndroidKeyStore")
                generator.initialize(
                    KeyPairGeneratorSpec.Builder(context)
                        .setAlias(alias)
                        .setKeySize(2048)
                        .setSubject(X500Principal("CN=YtMusic"))
                        .setSerialNumber(BigInteger.ONE)
                        .setStartDate(Date(0))
                        .setEndDate(Date(4102444800000L))
                        .build(),
                )
                generator.generateKeyPair()
            }
            val raw = ByteArray(32)
            SecureRandom().nextBytes(raw)
            return try {
                val wrapper = Cipher.getInstance("RSA/ECB/PKCS1Padding")
                wrapper.init(Cipher.ENCRYPT_MODE, ks.getCertificate(alias).publicKey)
                envelope.put("wrappedKey", Base64.encodeToString(wrapper.doFinal(raw), Base64.NO_WRAP))
                SecretKeySpec(raw.copyOf(), "AES")
            } finally {
                raw.fill(0)
            }
        }
    }
}
