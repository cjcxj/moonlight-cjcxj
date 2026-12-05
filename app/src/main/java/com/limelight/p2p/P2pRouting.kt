package com.limelight.p2p

/**
 * Loopback endpoints the embedded mesh exposes once [P2pMesh.proxyReady].
 * When active, every "connect to the host" path in the app is redirected here.
 */
object P2pRouting {
    const val LOOPBACK = "127.0.0.1"
    const val HTTP_PORT = 47989
    const val HTTPS_PORT = 47984

    fun active(): Boolean = P2pMesh.proxyReady
}
