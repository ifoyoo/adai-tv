package com.adai.tv.net

import android.annotation.SuppressLint
import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.TlsVersion
import java.net.InetAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

/**
 * OkHttp clients tuned specifically for Android 5.1 (API 21/22):
 * - Explicitly forces TLS 1.2 on old Android SSLSockets
 * - Tolerates expired/missing root CAs (like ISRG Root X1 missing on Android 5.1)
 * - Clean small connection pools to stay gentle on 512MB-1GB RAM TV boxes
 */
object HttpClients {

    const val DEFAULT_UA = "okhttp/3.15"

    @SuppressLint("CustomX509TrustManager")
    private val trustAllManager = object : X509TrustManager {
        @SuppressLint("TrustAllX509TrustManager")
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        @SuppressLint("TrustAllX509TrustManager")
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private fun createTls12SocketFactory(): SSLSocketFactory {
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf(trustAllManager), SecureRandom())
        return Tls12SocketFactory(sslContext.socketFactory)
    }

    private fun baseBuilder(connectSec: Long, readSec: Long, poolMax: Int): OkHttpClient.Builder {
        val tlsSpec = ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
            .tlsVersions(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2, TlsVersion.TLS_1_1)
            .build()
        val compatSpec = ConnectionSpec.Builder(ConnectionSpec.COMPATIBLE_TLS)
            .tlsVersions(TlsVersion.TLS_1_2, TlsVersion.TLS_1_1, TlsVersion.TLS_1_0)
            .build()

        return OkHttpClient.Builder()
            .connectTimeout(connectSec, TimeUnit.SECONDS)
            .readTimeout(readSec, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .connectionPool(ConnectionPool(poolMax, 60, TimeUnit.SECONDS))
            .connectionSpecs(listOf(tlsSpec, compatSpec, ConnectionSpec.CLEARTEXT))
            .sslSocketFactory(createTls12SocketFactory(), trustAllManager)
            .hostnameVerifier { _, _ -> true }
            .addInterceptor { chain ->
                val orig = chain.request()
                val req = if (orig.header("User-Agent") == null) {
                    orig.newBuilder().header("User-Agent", DEFAULT_UA).build()
                } else {
                    orig
                }
                chain.proceed(req)
            }
    }

    val apiClient: OkHttpClient by lazy {
        baseBuilder(connectSec = 6, readSec = 12, poolMax = 6).build()
    }

    val mediaClient: OkHttpClient by lazy {
        baseBuilder(connectSec = 8, readSec = 20, poolMax = 6)
            .addInterceptor(M3u8AdFilter.interceptor)
            .build()
    }

    private class Tls12SocketFactory(private val delegate: SSLSocketFactory) : SSLSocketFactory() {
        private val protocols = arrayOf("TLSv1.2", "TLSv1.1", "TLSv1")

        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

        override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket =
            patch(delegate.createSocket(s, host, port, autoClose))

        override fun createSocket(host: String?, port: Int): Socket =
            patch(delegate.createSocket(host, port))

        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            patch(delegate.createSocket(host, port, localHost, localPort))

        override fun createSocket(host: InetAddress?, port: Int): Socket =
            patch(delegate.createSocket(host, port))

        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            patch(delegate.createSocket(address, port, localAddress, localPort))

        private fun patch(socket: Socket): Socket {
            if (socket is SSLSocket) {
                try {
                    val supported = socket.supportedProtocols.toSet()
                    val enabled = protocols.filter { it in supported }.toTypedArray()
                    if (enabled.isNotEmpty()) {
                        socket.enabledProtocols = enabled
                    }
                } catch (_: Throwable) {
                }
            }
            return socket
        }
    }
}
