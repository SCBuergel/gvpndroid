package org.gnosisvpn.stub

/** The exit (Rust, `libgvpnexit.so`, rust/gnosis_vpn-exit-node). Only for [ExitService]'s process; not in every build. */
object ExitNative {
    /** null when the library loaded, otherwise why not. */
    val loadError: String? = try {
        System.loadLibrary("gvpnexit")
        null
    } catch (e: Throwable) {
        "${e.javaClass.simpleName}: ${e.message}"
    }

    @JvmStatic external fun init(context: android.content.Context)

    /** Runs the exit; returns only when it failed, and status.json in [home] says why. */
    @JvmStatic external fun run(home: String, provingFiles: String)

    /** Ends this process, after the node has saved its state. */
    @JvmStatic external fun stop()
}
