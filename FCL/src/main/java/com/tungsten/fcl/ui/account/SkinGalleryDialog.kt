package com.tungsten.fcl.ui.account

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.util.Base64
import android.widget.*
import androidx.appcompat.app.AlertDialog
import com.tungsten.fcl.R
import com.tungsten.fclauncher.utils.FCLPath
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Paged skin gallery (MineSkin public list) with player name search (Mojang). */
class SkinGalleryDialog(
    private val context: Context,
    private val onPicked: (path: String, slim: Boolean?) -> Unit
) {
    private val scope = MainScope()
    private var pageJob: Job? = null

    /** Cursor of each visited page; the first page has no cursor. */
    private val cursors = mutableListOf<String?>(null)
    private var page = 0

    private val search = EditText(context).apply {
        setHint(R.string.skin_gallery_search_hint)
        isSingleLine = true
    }
    private val grid = GridLayout(context).apply { columnCount = 4 }
    private val label = TextView(context).apply { setPadding(32, 0, 32, 0) }
    private val prev = Button(context).apply { text = "<" }
    private val next = Button(context).apply { text = ">" }
    private lateinit var dialog: AlertDialog

    fun show() {
        val find = Button(context).apply { setText(R.string.skin_gallery_search) }
        val top = LinearLayout(context).apply {
            addView(search, LinearLayout.LayoutParams(0, -2, 1f))
            addView(find)
        }
        val bottom = LinearLayout(context).apply {
            gravity = android.view.Gravity.CENTER
            addView(prev)
            addView(label)
            addView(next)
        }
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
            addView(top)
            addView(
                ScrollView(context).apply { addView(grid) },
                LinearLayout.LayoutParams(-1, 0, 1f)
            )
            addView(bottom)
        }
        find.setOnClickListener { findPlayer(search.text.toString().trim()) }
        prev.setOnClickListener { if (page > 0) load(page - 1) }
        next.setOnClickListener { load(page + 1) }
        dialog = AlertDialog.Builder(context)
            .setView(root)
            .setNegativeButton(R.string.dialog_negative, null)
            .create()
        dialog.setOnDismissListener { scope.cancel() }
        dialog.show()
        load(0)
    }

    private fun load(target: Int) {
        pageJob?.cancel()
        grid.removeAllViews()
        prev.isEnabled = false
        next.isEnabled = false
        label.text = "..."
        pageJob = scope.launch {
            try {
                val after = cursors[target]?.let { "&after=" + URLEncoder.encode(it, "UTF-8") } ?: ""
                val json = JSONObject(text("https://api.mineskin.org/v2/skins?size=$PAGE_SIZE$after"))
                page = target
                label.text = (page + 1).toString()
                prev.isEnabled = page > 0
                val cursor = json.optJSONObject("pagination")
                    ?.optJSONObject("next")?.optString("after").orEmpty()
                if (cursor.isNotEmpty()) {
                    if (cursors.size == page + 1) cursors.add(cursor)
                    next.isEnabled = true
                }
                val skins = json.getJSONArray("skins")
                for (i in 0 until skins.length()) {
                    val hash = skins.getJSONObject(i).optString("texture")
                    if (hash.isNotEmpty()) addSkin("https://textures.minecraft.net/texture/$hash")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                label.text = (page + 1).toString()
                prev.isEnabled = page > 0
                fail()
            }
        }
    }

    private fun CoroutineScope.addSkin(url: String) {
        val cell = ImageButton(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        val size = (64 * context.resources.displayMetrics.density).toInt()
        grid.addView(cell, GridLayout.LayoutParams().apply {
            width = size
            height = size
        })
        launch {
            try {
                val bytes = bytes(url)
                val skin = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@launch
                cell.setImageDrawable(BitmapDrawable(context.resources, face(skin)).apply {
                    isFilterBitmap = false
                })
                cell.setOnClickListener { pick(bytes, null) }
            } catch (e: CancellationException) {
                throw e
            } catch (ignored: Exception) {
                cell.isEnabled = false
            }
        }
    }

    /** Head front (8,8) plus the hat layer (40,8). */
    private fun face(skin: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val dst = Rect(0, 0, 8, 8)
        canvas.drawBitmap(skin, Rect(8, 8, 16, 16), dst, null)
        canvas.drawBitmap(skin, Rect(40, 8, 48, 16), dst, null)
        return out
    }

    private fun findPlayer(name: String) {
        if (!name.matches(Regex("[A-Za-z0-9_]{1,16}"))) return fail()
        scope.launch {
            try {
                val id = JSONObject(text("https://api.mojang.com/users/profiles/minecraft/$name"))
                    .getString("id")
                val profile = JSONObject(text("https://sessionserver.mojang.com/session/minecraft/profile/$id"))
                val value = profile.getJSONArray("properties").getJSONObject(0).getString("value")
                val skin = JSONObject(String(Base64.decode(value, Base64.DEFAULT)))
                    .getJSONObject("textures").getJSONObject("SKIN")
                val slim = skin.optJSONObject("metadata")?.optString("model") == "slim"
                pick(bytes(skin.getString("url").replace("http://", "https://")), slim)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail()
            }
        }
    }

    private fun pick(bytes: ByteArray, slim: Boolean?) {
        try {
            val file = File(FCLPath.CACHE_DIR, "gallery_skin_${System.currentTimeMillis()}.png")
            file.writeBytes(bytes)
            onPicked(file.absolutePath, slim)
            dialog.dismiss()
        } catch (e: Exception) {
            fail()
        }
    }

    private fun fail() =
        Toast.makeText(context, R.string.message_failed, Toast.LENGTH_SHORT).show()

    private suspend fun bytes(url: String): ByteArray = withContext(Dispatchers.IO) {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 10_000
        connection.readTimeout = 10_000
        connection.setRequestProperty("User-Agent", "ZernoLauncher")
        try {
            connection.inputStream.use { it.readBytes() }
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun text(url: String) = String(bytes(url))

    private companion object {
        const val PAGE_SIZE = 16
    }
}
