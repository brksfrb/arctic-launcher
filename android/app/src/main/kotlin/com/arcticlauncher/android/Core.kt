package com.arcticlauncher.android

import org.json.JSONObject

/** arctic-core (Rust, libarctic_android.so): accounts, Mojang's files, Fabric, the Arctic Client. */
object Core {
    init {
        System.loadLibrary("arctic_android")
    }

    @JvmStatic external fun init(context: android.content.Context?, dataDir: String): String
    @JvmStatic external fun versions(): String
    @JvmStatic external fun account(): String
    @JvmStatic external fun addOffline(name: String): String
    @JvmStatic external fun msaStart(): String
    @JvmStatic external fun msaFinish(): String
    @JvmStatic external fun msaCancel()
    @JvmStatic external fun prepare(version: String, runtime: String): String
    @JvmStatic external fun progress(): String

    /** Parses a reply, throwing its `error`. */
    fun json(reply: String): JSONObject {
        val o = JSONObject(reply)
        if (o.has("error")) throw IllegalStateException(o.getString("error"))
        return o
    }
}
