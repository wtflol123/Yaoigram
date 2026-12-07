package org.telegram.ytmusic

import android.text.TextUtils
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.SharedConfig
import org.telegram.utils.proxy.ProxySettings
import java.net.Authenticator
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal object YtHttpClient : NotificationCenter.NotificationCenterDelegate {

    private data class ProxyConfigSnapshot(
        val enabled: Boolean,
        val type: ProxySettings.Type?,
        val address: String,
        val port: Int,
        val user: String,
        val password: String,
    )

    private val lock = Any()
    private val proxyListeners = CopyOnWriteArrayList<Runnable>()
    private val activeSocksAuth = AtomicReference<ProxyConfigSnapshot?>(null)

    @Volatile
    private var observerRegistered = false

    @Volatile
    private var cachedSnapshot: ProxyConfigSnapshot? = null

    @Volatile
    private var cachedClient: OkHttpClient? = null

    private val sharedPool = ConnectionPool(8, 5, TimeUnit.MINUTES)

    @Volatile
    private var authenticatorInstalled = false

    fun getClient(): OkHttpClient {
        ensureObserver()
        val current = captureProxySnapshot()
        val existing = cachedClient
        if (existing != null && current == cachedSnapshot) {
            return existing
        }
        synchronized(lock) {
            val rechecked = captureProxySnapshot()
            val doubleChecked = cachedClient
            if (doubleChecked != null && rechecked == cachedSnapshot) {
                return doubleChecked
            }
            val built = buildClient(rechecked)
            cachedSnapshot = rechecked
            cachedClient = built
            return built
        }
    }

    fun addProxyChangedListener(listener: Runnable) {
        ensureObserver()
        proxyListeners.addIfAbsent(listener)
    }

    private fun ensureObserver() {
        if (observerRegistered) return
        synchronized(lock) {
            if (observerRegistered) return
            observerRegistered = true
            AndroidUtilities.runOnUIThread {
                NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.proxySettingsChanged)
            }
        }
    }

    override fun didReceivedNotification(id: Int, account: Int, vararg args: Any?) {
        if (id == NotificationCenter.proxySettingsChanged) {
            synchronized(lock) {
                cachedClient = null
                cachedSnapshot = null
            }
            for (listener in proxyListeners) {
                listener.run()
            }
        }
    }

    private fun captureProxySnapshot(): ProxyConfigSnapshot {
        val enabled = SharedConfig.isProxyEnabled()
        val info = if (enabled) SharedConfig.currentProxy else null
        val settings = info?.settings
        if (!enabled || settings == null || !settings.isValid || settings.type != ProxySettings.Type.SOCKS5) {
            return ProxyConfigSnapshot(false, settings?.type, "", 0, "", "")
        }
        return ProxyConfigSnapshot(
            enabled = true,
            type = settings.type,
            address = settings.address,
            port = settings.port,
            user = settings.user,
            password = settings.password,
        )
    }

    private fun buildClient(snapshot: ProxyConfigSnapshot): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectionPool(sharedPool)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)

        if (snapshot.enabled && snapshot.type == ProxySettings.Type.SOCKS5 &&
            !TextUtils.isEmpty(snapshot.address) && snapshot.port > 0
        ) {
            builder.proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress(snapshot.address, snapshot.port)))
            if (!TextUtils.isEmpty(snapshot.user) || !TextUtils.isEmpty(snapshot.password)) {
                activeSocksAuth.set(snapshot)
                installScopedSocksAuthenticator()
            } else {
                activeSocksAuth.set(null)
            }
        } else {
            activeSocksAuth.set(null)
        }
        return builder.build()
    }

    private fun installScopedSocksAuthenticator() {
        if (authenticatorInstalled) return
        synchronized(lock) {
            if (authenticatorInstalled) return
            authenticatorInstalled = true
            val previous = Authenticator.getDefault()
            Authenticator.setDefault(object : Authenticator() {
                override fun getPasswordAuthentication(): PasswordAuthentication? {
                    val snap = activeSocksAuth.get()
                    if (snap != null && snap.enabled && requestorType == RequestorType.PROXY) {
                        val protocol = requestingProtocol.orEmpty()
                        val hostMatch = requestingHost.equals(snap.address, ignoreCase = true) ||
                            requestingSite?.hostName.equals(snap.address, ignoreCase = true)
                        if (protocol.startsWith("SOCKS", ignoreCase = true) &&
                            requestingPort == snap.port &&
                            hostMatch
                        ) {
                            return PasswordAuthentication(snap.user, snap.password.toCharArray())
                        }
                    }
                    return null
                }
            })
            // Keep reference to avoid unused warning if inspected; we never fall back to leaking proxy creds.
            if (previous != null) {
                // Deliberately isolated for SOCKS5 proxy match only.
            }
        }
    }
}
