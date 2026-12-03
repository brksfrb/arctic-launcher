package com.arcticlauncher.android

import org.json.JSONObject

/**
 * arctic-core (Rust, libarctic_android.so): accounts, instances, Mojang's files, Fabric, the
 * Arctic Client, logs. The calls are listed in crates/arctic-android/src/api.rs.
 */
object Core {
    init {
        System.loadLibrary("arctic_android")
    }

    @JvmStatic external fun init(context: android.content.Context?, dataDir: String): String
    @JvmStatic private external fun call(method: String, args: String): String
    @JvmStatic external fun msaCancel()

    /** Runs one call, throwing its error. Slow calls belong on a background thread. */
    fun call(method: String, args: JSONObject? = null): JSONObject = json(call(method, args?.toString() ?: "{}"))

    /** Parses a reply, throwing its `error`. */
    fun json(reply: String): JSONObject {
        val o = JSONObject(reply)
        if (o.has("error")) throw IllegalStateException(o.getString("error"))
        return o
    }
}
