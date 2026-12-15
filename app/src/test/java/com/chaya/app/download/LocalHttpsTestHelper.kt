package com.chaya.app.download

import okhttp3.OkHttpClient
import java.io.File
import java.nio.file.Files
import java.security.KeyStore
import java.security.SecureRandom
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Ephemeral self-signed TLS material for local [okhttp3.mockwebserver.MockWebServer] tests covering
 * HTTPS same-origin redirects and HTTPS-to-HTTP downgrades without external test dependencies.
 */
object LocalHttpsTestHelper {

    private data class TlsMaterial(
        val serverSocketFactory: SSLSocketFactory,
        val clientSocketFactory: SSLSocketFactory,
        val trustManager: X509TrustManager,
    )

    private val material: TlsMaterial by lazy { createMaterial() }

    val serverSocketFactory: SSLSocketFactory
        get() = material.serverSocketFactory

    fun clientBuilder(): OkHttpClient.Builder = OkHttpClient.Builder()
        .sslSocketFactory(material.clientSocketFactory, material.trustManager)

    private fun createMaterial(): TlsMaterial {
        val password = "changeit".toCharArray()
        val keystoreFile = Files.createTempFile("chaya-test-tls", ".p12").toFile()
        keystoreFile.delete()
        try {
            val keytool = File(System.getProperty("java.home"), "bin/keytool").path
            val process = ProcessBuilder(
                keytool,
                "-genkeypair",
                "-alias", "localhost",
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-validity", "2",
                "-storetype", "PKCS12",
                "-keystore", keystoreFile.absolutePath,
                "-storepass", String(password),
                "-keypass", String(password),
                "-dname", "CN=localhost",
                "-ext", "san=dns:localhost,ip:127.0.0.1",
            )
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().readText()
            val exitCode = process.waitFor()
            check(exitCode == 0) { "keytool failed ($exitCode): $output" }

            val keyStore = KeyStore.getInstance("PKCS12")
            keystoreFile.inputStream().use { keyStore.load(it, password) }

            val keyManagerFactory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(keyStore, password)
            }
            val trustManagerFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(keyStore)
            }
            val trustManager = trustManagerFactory.trustManagers.filterIsInstance<X509TrustManager>().first()

            val serverContext = SSLContext.getInstance("TLS").apply {
                init(keyManagerFactory.keyManagers, null, SecureRandom())
            }
            val clientContext = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf(trustManager), SecureRandom())
            }

            return TlsMaterial(
                serverSocketFactory = serverContext.socketFactory,
                clientSocketFactory = clientContext.socketFactory,
                trustManager = trustManager,
            )
        } finally {
            keystoreFile.delete()
        }
    }
}
