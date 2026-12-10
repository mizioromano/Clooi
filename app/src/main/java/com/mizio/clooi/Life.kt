package com.mizio.clooi

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.MediaStore
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Le cose "di vita quotidiana": agenda del telefono, sveglie e timer, meteo (Open-Meteo, gratis),
 * foto nella galleria, avvisi su Telegram per il modo vigilanza.
 */
class Life(private val ctx: Context, private val prefs: Prefs) {

    // ---------------- Agenda ----------------

    /** Impegni di un giorno (0 = oggi, 1 = domani) come frasi: "alle 15:00 dentista". */
    fun events(dayOffset: Int): List<String> {
        val start = Calendar.getInstance().apply {
            add(Calendar.DAY_OF_YEAR, dayOffset); set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0)
        }
        val end = (start.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, 1) }
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
            android.content.ContentUris.appendId(it, start.timeInMillis)
            android.content.ContentUris.appendId(it, end.timeInMillis)
        }.build()
        val out = ArrayList<String>()
        val fmt = SimpleDateFormat("HH:mm", Locale.ITALIAN)
        try {
            ctx.contentResolver.query(uri, arrayOf(CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN, CalendarContract.Instances.ALL_DAY),
                null, null, CalendarContract.Instances.BEGIN)?.use { c ->
                while (c.moveToNext()) {
                    val title = c.getString(0) ?: continue
                    val allDay = c.getInt(2) == 1
                    out += if (allDay) title else "alle ${fmt.format(Date(c.getLong(1)))} $title"
                }
            }
        } catch (_: SecurityException) { return listOf("__permesso__") } catch (_: Exception) {}
        return out
    }

    /** Aggiunge un impegno nel calendario principale. [start] in millisecondi. */
    fun addEvent(title: String, start: Long, minutes: Int = 60): Boolean {
        return try {
            val calId = ctx.contentResolver.query(CalendarContract.Calendars.CONTENT_URI,
                arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.IS_PRIMARY, CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL),
                "${CalendarContract.Calendars.VISIBLE} = 1", null, null)?.use { c ->
                var best: Long? = null
                while (c.moveToNext()) {
                    val access = c.getInt(2)
                    if (access < CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR) continue
                    if (best == null || c.getInt(1) == 1) best = c.getLong(0)
                }
                best
            } ?: return false
            val v = ContentValues().apply {
                put(CalendarContract.Events.CALENDAR_ID, calId)
                put(CalendarContract.Events.TITLE, title)
                put(CalendarContract.Events.DTSTART, start)
                put(CalendarContract.Events.DTEND, start + minutes * 60_000L)
                put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().id)
            }
            ctx.contentResolver.insert(CalendarContract.Events.CONTENT_URI, v) != null
        } catch (_: Exception) { false }
    }

    // ---------------- Sveglie e timer (app Orologio) ----------------

    fun setAlarm(hour: Int, minute: Int, label: String): Boolean = try {
        ctx.startActivity(Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour); putExtra(AlarmClock.EXTRA_MINUTES, minute)
            putExtra(AlarmClock.EXTRA_MESSAGE, label); putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }); true
    } catch (_: Exception) { false }

    fun setTimer(seconds: Int, label: String): Boolean = try {
        ctx.startActivity(Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds); putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true); addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }); true
    } catch (_: Exception) { false }

    // ---------------- Meteo (Open-Meteo, gratis, senza chiave) ----------------

    private fun get(url: String): JSONObject {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 10000
        return JSONObject(c.inputStream.bufferedReader().use { it.readText() })
    }

    private fun wmo(code: Int) = when (code) {
        0 -> "sereno"; 1 -> "quasi sereno"; 2 -> "poco nuvoloso"; 3 -> "nuvoloso"
        45, 48 -> "nebbia"; 51, 53, 55, 56, 57 -> "pioviggine"; 61, 63, 80, 81 -> "pioggia"; 65, 82 -> "pioggia forte"
        66, 67 -> "pioggia gelata"; 71, 73, 75, 77, 85, 86 -> "neve"; 95, 96, 99 -> "temporale"; else -> "variabile"
    }

    /** Frase sul meteo di oggi (0) o domani (1) per la città impostata; null se manca la città o internet. */
    suspend fun weather(day: Int = 0): String? = withContext(Dispatchers.IO) {
        val city = prefs.city.ifBlank { return@withContext null }
        try {
            val g = get("https://geocoding-api.open-meteo.com/v1/search?name=${URLEncoder.encode(city, "UTF-8")}&count=1&language=it")
            val r = g.optJSONArray("results")?.optJSONObject(0) ?: return@withContext null
            val f = get("https://api.open-meteo.com/v1/forecast?latitude=${r.getDouble("latitude")}&longitude=${r.getDouble("longitude")}" +
                "&current=temperature_2m,weather_code&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max&timezone=auto&forecast_days=2")
            val d = f.getJSONObject("daily")
            val txt = wmo(d.getJSONArray("weather_code").getInt(day))
            val max = d.getJSONArray("temperature_2m_max").getDouble(day).toInt()
            val min = d.getJSONArray("temperature_2m_min").getDouble(day).toInt()
            val rain = d.optJSONArray("precipitation_probability_max")?.optInt(day, 0) ?: 0
            val now = if (day == 0) f.optJSONObject("current")?.optDouble("temperature_2m")?.let { "adesso ci sono ${it.toInt()} gradi, " } ?: "" else ""
            "A ${r.getString("name")} ${if (day == 0) "oggi" else "domani"} $txt, ${now}minima $min e massima $max" +
                (if (rain >= 40) ", probabilità di pioggia $rain per cento: prendi l'ombrello!" else ".")
        } catch (_: Exception) { null }
    }

    // ---------------- Foto nella galleria ----------------

    fun savePhoto(b64: String): Boolean = try {
        val name = "Clooi_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg"
        val v = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Clooi")
        }
        val uri = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v)!!
        ctx.contentResolver.openOutputStream(uri)!!.use { it.write(Base64.decode(b64, Base64.NO_WRAP)) }
        true
    } catch (_: Exception) { false }

    // ---------------- Telegram (modo vigilanza) ----------------

    val telegramReady get() = prefs.telegramToken.isNotBlank() && prefs.telegramChat.isNotBlank()

    suspend fun telegram(text: String, photoB64: String? = null): Boolean = withContext(Dispatchers.IO) {
        if (!telegramReady) return@withContext false
        try {
            val base = "https://api.telegram.org/bot${prefs.telegramToken}"
            if (photoB64 == null) {
                val c = URL("$base/sendMessage?chat_id=${prefs.telegramChat}&text=${URLEncoder.encode(text, "UTF-8")}").openConnection() as HttpURLConnection
                c.responseCode == 200
            } else {
                val boundary = "clooi" + System.currentTimeMillis()
                val c = URL("$base/sendPhoto").openConnection() as HttpURLConnection
                c.requestMethod = "POST"; c.doOutput = true
                c.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                DataOutputStream(c.outputStream).use { o ->
                    fun field(n: String, v: String) {
                        o.writeBytes("--$boundary\r\nContent-Disposition: form-data; name=\"$n\"\r\n\r\n"); o.write(v.toByteArray()); o.writeBytes("\r\n")
                    }
                    field("chat_id", prefs.telegramChat)
                    field("caption", text)
                    o.writeBytes("--$boundary\r\nContent-Disposition: form-data; name=\"photo\"; filename=\"clooi.jpg\"\r\nContent-Type: image/jpeg\r\n\r\n")
                    o.write(Base64.decode(photoB64, Base64.NO_WRAP))
                    o.writeBytes("\r\n--$boundary--\r\n")
                }
                c.responseCode == 200
            }
        } catch (_: Exception) { false }
    }
}
