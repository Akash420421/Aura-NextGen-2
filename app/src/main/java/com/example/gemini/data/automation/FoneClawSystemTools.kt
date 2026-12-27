package com.example.gemini.data.automation

import android.Manifest
import android.app.ActivityManager
import android.bluetooth.BluetoothManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.CalendarContract
import android.provider.CallLog
import android.provider.MediaStore
import android.provider.Settings
import android.provider.Telephony
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.example.gemini.data.permissions.AuraPermissionGate
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * FoneClaw + Phone-MCP inspired no-root Android device utilities:
 * - SMS Inbox reader (with READ_SMS gate)
 * - Call Log reader (with READ_CALL_LOG gate)
 * - Calendar event list & creation (with Calendar permission gate / ACTION_INSERT fallback)
 * - Comprehensive Device Health & Permission Audit
 * - Shared-storage File Finder & Latest Screenshot/Photo Opener
 */
object FoneClawSystemTools {

    private fun fmtTime(ms: Long): String =
        if (ms <= 0L) "unknown" else SimpleDateFormat("dd MMM h:mm a", Locale.getDefault()).format(Date(ms))

    fun readSmsMessages(context: Context, limit: Int = 8, query: String? = null): JSONObject {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) {
            AuraPermissionGate.request(
                context = context,
                type = AuraPermissionGate.PermissionType.READ_SMS,
                title = "SMS Access",
                message = "Allow SMS access to read recent messages and OTP codes.",
                allowLabel = "Allow"
            )
            return JSONObject().put("status", "permission_required").put("permission", "READ_SMS")
                .put("message", "SMS permission required. Allow popup screen par dikha diya hai.")
        }

        val capped = limit.coerceIn(1, 25)
        val filter = query?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }
        val items = JSONArray()
        runCatching {
            val cr = context.contentResolver
            cr.query(
                Telephony.Sms.Inbox.CONTENT_URI,
                arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE),
                null,
                null,
                "${Telephony.Sms.DATE} DESC"
            )?.use { c ->
                val addrIdx = c.getColumnIndexOrThrow(Telephony.Sms.ADDRESS)
                val bodyIdx = c.getColumnIndexOrThrow(Telephony.Sms.BODY)
                val dateIdx = c.getColumnIndexOrThrow(Telephony.Sms.DATE)
                while (c.moveToNext() && items.length() < capped) {
                    val sender = c.getString(addrIdx).orEmpty()
                    val body = c.getString(bodyIdx).orEmpty().take(280)
                    val date = c.getLong(dateIdx)
                    if (filter != null && !sender.lowercase(Locale.ROOT).contains(filter) &&
                        !body.lowercase(Locale.ROOT).contains(filter)
                    ) continue
                    val otp = AccessibilityGestureMath.extractOtpCode(body)
                    items.put(JSONObject().apply {
                        put("sender", sender)
                        put("body", body)
                        put("time", fmtTime(date))
                        if (otp != null) put("otp", otp)
                    })
                }
            }
        }.onFailure {
            return JSONObject().put("status", "error").put("message", "Could not read SMS: ${it.message}")
        }

        val summary = if (items.length() == 0) {
            "No matching SMS messages found."
        } else {
            buildString {
                append("Found ${items.length()} recent SMS:\n")
                for (i in 0 until items.length()) {
                    val o = items.getJSONObject(i)
                    append("${i + 1}. ${o.optString("sender")} (${o.optString("time")}): ${o.optString("body").take(140)}\n")
                }
            }.trim()
        }
        return JSONObject().put("status", "success").put("count", items.length()).put("messages", items).put("message", summary)
    }

    fun readCallLogs(context: Context, limit: Int = 10, filterType: String? = null): JSONObject {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
            AuraPermissionGate.request(
                context = context,
                type = AuraPermissionGate.PermissionType.READ_CALL_LOG,
                title = "Call Log Access",
                message = "Allow Call Log access to view recent or missed calls.",
                allowLabel = "Allow"
            )
            return JSONObject().put("status", "permission_required").put("permission", "READ_CALL_LOG")
                .put("message", "Call log permission popup screen par dikha diya hai.")
        }

        val wantedType = when (filterType?.lowercase(Locale.ROOT)?.trim()) {
            "missed" -> CallLog.Calls.MISSED_TYPE
            "incoming" -> CallLog.Calls.INCOMING_TYPE
            "outgoing" -> CallLog.Calls.OUTGOING_TYPE
            else -> null
        }
        val capped = limit.coerceIn(1, 25)
        val arr = JSONArray()
        runCatching {
            val selection = wantedType?.let { "${CallLog.Calls.TYPE} = ?" }
            val selArgs = wantedType?.let { arrayOf(it.toString()) }
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls.CACHED_NAME, CallLog.Calls.NUMBER, CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION),
                selection,
                selArgs,
                "${CallLog.Calls.DATE} DESC"
            )?.use { c ->
                val nameI = c.getColumnIndexOrThrow(CallLog.Calls.CACHED_NAME)
                val numI = c.getColumnIndexOrThrow(CallLog.Calls.NUMBER)
                val typeI = c.getColumnIndexOrThrow(CallLog.Calls.TYPE)
                val dateI = c.getColumnIndexOrThrow(CallLog.Calls.DATE)
                val durI = c.getColumnIndexOrThrow(CallLog.Calls.DURATION)
                while (c.moveToNext() && arr.length() < capped) {
                    val name = c.getString(nameI)?.takeIf { it.isNotBlank() } ?: "Unknown"
                    val num = c.getString(numI).orEmpty()
                    val tStr = when (c.getInt(typeI)) {
                        CallLog.Calls.MISSED_TYPE -> "Missed"
                        CallLog.Calls.INCOMING_TYPE -> "Incoming"
                        CallLog.Calls.OUTGOING_TYPE -> "Outgoing"
                        else -> "Other"
                    }
                    arr.put(JSONObject().apply {
                        put("name", name)
                        put("number", num)
                        put("type", tStr)
                        put("time", fmtTime(c.getLong(dateI)))
                        put("duration_sec", c.getLong(durI))
                    })
                }
            }
        }.onFailure {
            return JSONObject().put("status", "error").put("message", "Could not read call logs: ${it.message}")
        }

        val summary = if (arr.length() == 0) {
            "No matching call log entries found."
        } else {
            buildString {
                append("Recent calls (${arr.length()}):\n")
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    append("${i + 1}. [${o.optString("type")}] ${o.optString("name")} (${o.optString("number")}) · ${o.optString("time")}\n")
                }
            }.trim()
        }
        return JSONObject().put("status", "success").put("count", arr.length()).put("calls", arr).put("message", summary)
    }

    fun manageCalendar(
        context: Context,
        action: String = "list",
        title: String = "",
        startMillis: Long = 0L,
        endMillis: Long = 0L,
        description: String = "",
        location: String = ""
    ): JSONObject {
        val act = action.lowercase(Locale.ROOT).trim()
        if (act == "create" || act == "add") {
            if (title.isBlank()) {
                return JSONObject().put("status", "error").put("message", "Calendar event title cannot be empty.")
            }
            val start = if (startMillis > 0L) startMillis else System.currentTimeMillis() + 3_600_000L
            val end = if (endMillis > start) endMillis else start + 3_600_000L
            val hasWrite = ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED
            if (!hasWrite) {
                // Safe Intent fallback — opens Calendar app prefilled without requiring silent WRITE permission!
                val intent = Intent(Intent.ACTION_INSERT).apply {
                    data = CalendarContract.Events.CONTENT_URI
                    putExtra(CalendarContract.Events.TITLE, title)
                    putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, start)
                    putExtra(CalendarContract.EXTRA_EVENT_END_TIME, end)
                    if (description.isNotBlank()) putExtra(CalendarContract.Events.DESCRIPTION, description)
                    if (location.isNotBlank()) putExtra(CalendarContract.Events.EVENT_LOCATION, location)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val launched = ActivityLauncherHelper.startActivitySafely(context, intent)
                return JSONObject().put("status", if (launched) "success" else "error")
                    .put("message", if (launched) "Opened Calendar with pre-filled event '$title' (${fmtTime(start)})." else "Could not open Calendar app.")
            }
            val calId = findPrimaryCalendarId(context)
            if (calId != null) {
                val values = ContentValues().apply {
                    put(CalendarContract.Events.DTSTART, start)
                    put(CalendarContract.Events.DTEND, end)
                    put(CalendarContract.Events.TITLE, title)
                    put(CalendarContract.Events.DESCRIPTION, description)
                    put(CalendarContract.Events.EVENT_LOCATION, location)
                    put(CalendarContract.Events.CALENDAR_ID, calId)
                    put(CalendarContract.Events.EVENT_TIMEZONE, java.util.TimeZone.getDefault().id)
                }
                val uri = runCatching { context.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values) }.getOrNull()
                if (uri != null) {
                    return JSONObject().put("status", "success")
                        .put("message", "Added calendar event '$title' at ${fmtTime(start)}.")
                }
            }
        }

        // list upcoming events
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) {
            AuraPermissionGate.request(
                context = context,
                type = AuraPermissionGate.PermissionType.READ_CALENDAR,
                title = "Calendar Access",
                message = "Allow Calendar access to view upcoming events.",
                allowLabel = "Allow"
            )
            return JSONObject().put("status", "permission_required").put("permission", "READ_CALENDAR")
                .put("message", "Calendar permission popup screen par dikha diya hai.")
        }

        val now = System.currentTimeMillis()
        val events = JSONArray()
        runCatching {
            context.contentResolver.query(
                CalendarContract.Events.CONTENT_URI,
                arrayOf(CalendarContract.Events.TITLE, CalendarContract.Events.DTSTART, CalendarContract.Events.EVENT_LOCATION),
                "${CalendarContract.Events.DTSTART} >= ? AND ${CalendarContract.Events.DELETED} = 0",
                arrayOf((now - 3_600_000L).toString()),
                "${CalendarContract.Events.DTSTART} ASC"
            )?.use { c ->
                val tI = c.getColumnIndexOrThrow(CalendarContract.Events.TITLE)
                val sI = c.getColumnIndexOrThrow(CalendarContract.Events.DTSTART)
                val lI = c.getColumnIndexOrThrow(CalendarContract.Events.EVENT_LOCATION)
                while (c.moveToNext() && events.length() < 12) {
                    events.put(JSONObject().apply {
                        put("title", c.getString(tI).orEmpty())
                        put("start", fmtTime(c.getLong(sI)))
                        val loc = c.getString(lI).orEmpty()
                        if (loc.isNotBlank()) put("location", loc)
                    })
                }
            }
        }
        val summary = if (events.length() == 0) {
            "No upcoming calendar events found."
        } else {
            buildString {
                append("Upcoming calendar events:\n")
                for (i in 0 until events.length()) {
                    val o = events.getJSONObject(i)
                    append("${i + 1}. ${o.optString("title")} · ${o.optString("start")}\n")
                }
            }.trim()
        }
        return JSONObject().put("status", "success").put("count", events.length()).put("events", events).put("message", summary)
    }

    private fun findPrimaryCalendarId(context: Context): Long? = runCatching {
        context.contentResolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.IS_PRIMARY),
            null,
            null,
            null
        )?.use { c ->
            var firstId: Long? = null
            val idI = c.getColumnIndexOrThrow(CalendarContract.Calendars._ID)
            val primI = c.getColumnIndex(CalendarContract.Calendars.IS_PRIMARY)
            while (c.moveToNext()) {
                val id = c.getLong(idI)
                if (firstId == null) firstId = id
                if (primI >= 0 && c.getInt(primI) == 1) return@use id
            }
            firstId
        }
    }.getOrNull()

    fun getDeviceHealthSnapshot(context: Context): JSONObject {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mi = ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) }
        val stat = runCatching { StatFs(Environment.getDataDirectory().path) }.getOrNull()
        val freeStorageGb = stat?.let { (it.availableBytes / (1024.0 * 1024.0 * 1024.0)) } ?: 0.0
        val totalStorageGb = stat?.let { (it.totalBytes / (1024.0 * 1024.0 * 1024.0)) } ?: 0.0
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val batteryPct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val btMgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val btOn = runCatching { btMgr?.adapter?.isEnabled == true }.getOrDefault(false)
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val netCaps = runCatching { cm?.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()
        val netKind = when {
            netCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "Wi-Fi"
            netCaps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "Mobile Data"
            netCaps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "Ethernet"
            else -> "Offline/Unknown"
        }
        val availRamGb = mi.availMem / (1024.0 * 1024.0 * 1024.0)
        val totalRamGb = mi.totalMem / (1024.0 * 1024.0 * 1024.0)
        val summary = String.format(
            Locale.US,
            "Battery %d%% | Storage %.1f/%.1f GB free | RAM %.1f/%.1f GB free | Network: %s | Bluetooth: %s | Accessibility: %s",
            batteryPct, freeStorageGb, totalStorageGb, availRamGb, totalRamGb, netKind,
            if (btOn) "ON" else "OFF",
            if (AutomationAccessibilityService.instance != null) "ACTIVE" else "OFF"
        )
        return JSONObject().apply {
            put("status", "success")
            put("battery_percent", batteryPct)
            put("storage_free_gb", String.format(Locale.US, "%.1f", freeStorageGb))
            put("storage_total_gb", String.format(Locale.US, "%.1f", totalStorageGb))
            put("ram_free_gb", String.format(Locale.US, "%.1f", availRamGb))
            put("ram_total_gb", String.format(Locale.US, "%.1f", totalRamGb))
            put("network", netKind)
            put("bluetooth_enabled", btOn)
            put("accessibility_active", AutomationAccessibilityService.instance != null)
            put("message", summary)
        }
    }

    fun auditDevicePermissions(context: Context): JSONObject {
        val report = JSONObject()
        val missing = mutableListOf<String>()
        for (p in AuraPermissionGate.PermissionType.values()) {
            val granted = AuraPermissionGate.isGranted(context, p)
            report.put(p.name, granted)
            if (!granted) missing += p.name
        }
        val msg = if (missing.isEmpty()) {
            "All key Aura permissions are granted."
        } else {
            "Granted: ${AuraPermissionGate.PermissionType.values().size - missing.size}, Missing: ${missing.joinToString(", ")}."
        }
        return JSONObject().put("status", "success").put("permissions", report).put("missing", JSONArray(missing)).put("message", msg)
    }

    fun searchDeviceFiles(query: String, limit: Int = 15): JSONObject {
        val clean = query.trim().lowercase(Locale.ROOT)
        if (clean.isBlank()) return JSONObject().put("status", "error").put("message", "File search query cannot be empty.")
        val capped = limit.coerceIn(1, 30)
        val roots = listOfNotNull(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM)
        ).filter { it.exists() && it.canRead() }

        val matches = JSONArray()
        fun walk(dir: File, depth: Int) {
            if (depth > 3 || matches.length() >= capped) return
            val children = runCatching { dir.listFiles() }.getOrNull() ?: return
            for (f in children) {
                if (matches.length() >= capped) break
                if (f.name.startsWith(".")) continue
                if (f.name.lowercase(Locale.ROOT).contains(clean)) {
                    matches.put(JSONObject().apply {
                        put("name", f.name)
                        put("path", f.absolutePath)
                        put("is_dir", f.isDirectory)
                        put("size_kb", if (f.isFile) (f.length() / 1024L) else 0L)
                    })
                }
                if (f.isDirectory) walk(f, depth + 1)
            }
        }
        roots.forEach { walk(it, 0) }

        val summary = if (matches.length() == 0) {
            "No files matching '$query' found in Downloads, Documents, Pictures, or DCIM."
        } else {
            buildString {
                append("Found ${matches.length()} matching files:\n")
                for (i in 0 until matches.length()) {
                    val o = matches.getJSONObject(i)
                    append("${i + 1}. ${o.optString("name")} (${o.optString("path")})\n")
                }
            }.trim()
        }
        return JSONObject().put("status", "success").put("count", matches.length()).put("files", matches).put("message", summary)
    }

    fun openLatestMediaOrScreenshot(context: Context, screenshotsOnly: Boolean = true, oneBasedIndex: Int = 1): JSONObject {
        if (!AuraPermissionGate.isGranted(context, AuraPermissionGate.PermissionType.READ_MEDIA_IMAGES)) {
            AuraPermissionGate.requestMediaImagesPermission(context, "opening gallery photos and screenshots")
            return JSONObject().put("status", "permission_required").put("permission", "READ_MEDIA_IMAGES")
                .put("message", "Photos & Media permission popup screen par dikha diya hai.")
        }

        val targetIdx = oneBasedIndex.coerceAtLeast(1)
        val sel = if (screenshotsOnly) {
            "LOWER(${MediaStore.Images.Media.DISPLAY_NAME}) LIKE '%screenshot%' OR LOWER(${MediaStore.Images.Media.RELATIVE_PATH}) LIKE '%screenshot%'"
        } else null
        var matchedUri: Uri? = null
        var matchedName = ""
        runCatching {
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME),
                sel,
                null,
                "${MediaStore.Images.Media.DATE_MODIFIED} DESC"
            )?.use { c ->
                val idI = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameI = c.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                var pos = 0
                while (c.moveToNext()) {
                    pos++
                    if (pos == targetIdx) {
                        val id = c.getLong(idI)
                        matchedUri = Uri.withAppendedPath(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id.toString())
                        matchedName = c.getString(nameI).orEmpty()
                        break
                    }
                }
            }
        }
        val uri = matchedUri ?: return JSONObject().put("status", "error")
            .put("message", if (screenshotsOnly) "No matching screenshot found (#$targetIdx)." else "No matching gallery image found (#$targetIdx).")

        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "image/*")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val opened = ActivityLauncherHelper.startActivitySafely(context, viewIntent)
        return JSONObject().put("status", if (opened) "success" else "error")
            .put("name", matchedName)
            .put("message", if (opened) "Opened '$matchedName' on screen." else "Found '$matchedName', but no viewer handled image preview.")
    }
    /**
     * Searches gallery photos/screenshots in MediaStore by filename, album or relative path keyword.
     * When openFirst is true and a match exists, opens the newest match in the system image viewer.
     */
    fun searchGalleryPhotos(
        context: Context,
        query: String = "",
        limit: Int = 10,
        screenshotsOnly: Boolean = false,
        openFirst: Boolean = true
    ): JSONObject {
        if (!AuraPermissionGate.isGranted(context, AuraPermissionGate.PermissionType.READ_MEDIA_IMAGES)) {
            AuraPermissionGate.requestMediaImagesPermission(context, "searching gallery photos and screenshots")
            return JSONObject().put("status", "permission_required").put("permission", "READ_MEDIA_IMAGES")
                .put("message", "Photos & Media permission popup screen par dikha diya hai.")
        }
        val q = query.trim().lowercase(Locale.ROOT)
        val capped = limit.coerceIn(1, 30)
        val clauses = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (q.isNotBlank()) {
            clauses += "(LOWER(${MediaStore.Images.Media.DISPLAY_NAME}) LIKE ? OR LOWER(${MediaStore.Images.Media.RELATIVE_PATH}) LIKE ?)"
            args += "%$q%"
            args += "%$q%"
        }
        if (screenshotsOnly) {
            clauses += "(LOWER(${MediaStore.Images.Media.DISPLAY_NAME}) LIKE '%screenshot%' OR LOWER(${MediaStore.Images.Media.RELATIVE_PATH}) LIKE '%screenshot%')"
        }
        val selection = clauses.takeIf { it.isNotEmpty() }?.joinToString(" AND ")
        val photos = JSONArray()
        var firstUri: Uri? = null
        var firstUriName = ""
        runCatching {
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                arrayOf(
                    MediaStore.Images.Media._ID,
                    MediaStore.Images.Media.DISPLAY_NAME,
                    MediaStore.Images.Media.RELATIVE_PATH,
                    MediaStore.Images.Media.DATE_MODIFIED
                ),
                selection,
                args.takeIf { it.isNotEmpty() }?.toTypedArray(),
                "${MediaStore.Images.Media.DATE_MODIFIED} DESC"
            )?.use { c ->
                val idI = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameI = c.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val relI = c.getColumnIndex(MediaStore.Images.Media.RELATIVE_PATH)
                val dateI = c.getColumnIndex(MediaStore.Images.Media.DATE_MODIFIED)
                while (c.moveToNext() && photos.length() < capped) {
                    val id = c.getLong(idI)
                    val name = c.getString(nameI).orEmpty()
                    val rel = if (relI >= 0) c.getString(relI).orEmpty() else ""
                    val modified = if (dateI >= 0) c.getLong(dateI) * 1000L else 0L
                    val uri = Uri.withAppendedPath(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id.toString())
                    if (firstUri == null) {
                        firstUri = uri
                        firstUriName = name
                    }
                    photos.put(JSONObject().apply {
                        put("name", name)
                        put("album", rel)
                        put("date", fmtTime(modified))
                        put("uri", uri.toString())
                    })
                }
            }
        }
        if (photos.length() == 0) {
            return JSONObject().put("status", "not_found").put("count", 0).put("photos", photos)
                .put("message", if (q.isBlank()) "No matching gallery photos found." else "No gallery photo found matching '$query'.")
        }
        var opened = false
        if (openFirst && firstUri != null) {
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(firstUri, "image/*")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            opened = ActivityLauncherHelper.startActivitySafely(context, viewIntent)
        }
        val summary = buildString {
            append("Found ${photos.length()} gallery photo(s)")
            if (q.isNotBlank()) append(" matching '$query'")
            append(": ")
            append((0 until photos.length()).joinToString(", ") { i ->
                val o = photos.getJSONObject(i)
                o.optString("name") + if (o.optString("album").isNotBlank()) " (${o.optString("album")})" else ""
            })
            if (opened) append(". Opened '$firstUriName' on screen.") else append(".")
        }
        return JSONObject().put("status", "success").put("count", photos.length())
            .put("photos", photos).put("opened", opened)
            .put("opened_name", if (opened) firstUriName else "")
            .put("message", summary)
    }

}
