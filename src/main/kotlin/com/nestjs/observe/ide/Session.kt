package com.nestjs.observe.ide

import com.google.gson.Gson
import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.util.messages.Topic
import com.intellij.util.net.JdkProxyProvider
import com.intellij.util.net.ssl.CertificateManager
import com.nestjs.observe.core.HttpSender
import com.nestjs.observe.core.ObserveApi
import com.nestjs.observe.core.httpSender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/** Heard by every open project: the sign-in or an IDE-wide setting changed. */
fun interface ObserveListener {
    fun changed(sessionChanged: Boolean)

    companion object {
        @Topic.AppLevel
        val TOPIC: Topic<ObserveListener> = Topic(ObserveListener::class.java, Topic.BroadcastDirection.NONE)

        fun publish(sessionChanged: Boolean) =
            ApplicationManager.getApplication().messageBus.syncPublisher(TOPIC).changed(sessionChanged)
    }
}

/**
 * The token, in the IDE's password storage (the system keychain), beside the
 * address of the server that issued it: it is only ever sent back there.
 */
@Service(Service.Level.APP)
class Session(private val scope: CoroutineScope) {
    private class Stored(val apiUrl: String, val token: String)

    private val attributes = CredentialAttributes(generateServiceName("NestJS Observe", "session"))

    @Volatile
    private var current: Stored? = null

    private val changed = AtomicBoolean()

    /** The keychain is read once, off the UI thread: it may ask to be unlocked. */
    private val loading = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
        val stored = PasswordSafe.instance.getPassword(attributes)
        val known = runCatching { Gson().fromJson(stored, Stored::class.java) }.getOrNull()
        // Not over a sign-in or sign-out made while the keychain was being read.
        if (changed.compareAndSet(false, true)) {
            current = known
            ObserveListener.publish(sessionChanged = true)
        }
    }

    /** Null also while it is being read; `ObserveListener` tells when it is. */
    val token: String?
        get() {
            loading.start()
            return current?.takeIf { it.apiUrl == ObserveSettings.get().apiUrl }?.token
        }

    /** False only until the keychain has answered, when "signed out" would be a guess. */
    val isKnown: Boolean
        get() {
            loading.start()
            return loading.isCompleted
        }

    val http: HttpSender by lazy {
        httpSender {
            val proxy = JdkProxyProvider.getInstance()
            proxy(proxy.proxySelector)
            authenticator(proxy.authenticator)
            sslContext(CertificateManager.getInstance().sslContext)
        }
    }

    val api: ObserveApi? get() = token?.let { ObserveApi(ObserveSettings.get().apiUrl, it, http) }

    fun signedIn(apiUrl: String, token: String) = store(Stored(apiUrl, token))

    fun signOut() = store(null)

    private fun store(value: Stored?) {
        changed.set(true)
        current = value
        scope.launch(Dispatchers.IO) {
            PasswordSafe.instance.set(attributes, value?.let { Credentials("token", Gson().toJson(it)) })
        }
        ObserveListener.publish(sessionChanged = true)
    }

    companion object {
        fun get(): Session = service()
    }
}
