package com.example.micinject

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import rikka.shizuku.Shizuku

/** Shared Shizuku helper arguments. Raise VERSION after every update so a fresh helper starts. */
object Helper {
    const val VERSION = 21

    fun args(ctx: Context): Shizuku.UserServiceArgs =
        Shizuku.UserServiceArgs(ComponentName(ctx.packageName, MicService::class.java.name))
            .processNameSuffix("mic")
            .daemon(false)
            .version(VERSION)
}

class Sound(val uri: Uri, val name: String)

/** The list of sounds shown in the notification, kept in SharedPreferences. */
object SoundStore {
    private fun prefs(c: Context) = c.getSharedPreferences("board", Context.MODE_PRIVATE)

    fun load(c: Context): List<Sound> = try {
        val arr = JSONArray(prefs(c).getString("sounds", "[]"))
        (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Sound(Uri.parse(o.getString("uri")), o.getString("name"))
        }
    } catch (_: Throwable) {
        emptyList()
    }

    fun add(c: Context, uri: Uri, name: String) {
        val list = load(c)
        if (list.any { it.uri == uri }) return
        val arr = JSONArray()
        for (s in list) arr.put(JSONObject().put("uri", s.uri.toString()).put("name", s.name))
        arr.put(JSONObject().put("uri", uri.toString()).put("name", name))
        prefs(c).edit().putString("sounds", arr.toString()).apply()
    }

    fun clear(c: Context) {
        prefs(c).edit().putString("sounds", "[]").apply()
    }

    fun loop(c: Context): Boolean = prefs(c).getBoolean("loop", false)

    fun setLoop(c: Context, v: Boolean) {
        prefs(c).edit().putBoolean("loop", v).apply()
    }
}
