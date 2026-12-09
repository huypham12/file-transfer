package com.filetransfer.app.core.security.keystore

import java.net.Socket
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager

/**
 * [X509ExtendedKeyManager] tối giản chỉ định đúng một cặp (PrivateKey, X509Certificate) cho TLS mTLS.
 * Trên thiết bị Android thật, [privateKey] là handle trực tiếp từ `AndroidKeyStore` (TEE/StrongBox)
 * nên vật liệu khóa riêng tư không bao giờ bị xuất ra RAM.
 */
internal class SingleEntryTlsKeyManager(
    private val alias: String,
    private val privateKey: PrivateKey,
    private val certChain: Array<X509Certificate>
) : X509ExtendedKeyManager() {

    override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
        arrayOf(alias)

    override fun chooseClientAlias(
        keyType: Array<out String>?,
        issuers: Array<out Principal>?,
        socket: Socket?
    ): String = alias

    override fun chooseEngineClientAlias(
        keyType: Array<out String>?,
        issuers: Array<out Principal>?,
        engine: SSLEngine?
    ): String = alias

    override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
        arrayOf(alias)

    override fun chooseServerAlias(
        keyType: String?,
        issuers: Array<out Principal>?,
        socket: Socket?
    ): String = alias

    override fun chooseEngineServerAlias(
        keyType: String?,
        issuers: Array<out Principal>?,
        engine: SSLEngine?
    ): String = alias

    override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
        if (alias == this.alias) certChain.copyOf() else null

    override fun getPrivateKey(alias: String?): PrivateKey? =
        if (alias == this.alias) privateKey else null
}
