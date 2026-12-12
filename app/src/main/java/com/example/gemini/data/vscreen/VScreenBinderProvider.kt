package com.example.gemini.data.vscreen

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle

/**
 * Receives the virtual screen helper's binder in ADB and root mode ([VScreenMain] calls it as shell or root, like
 * Shizuku hands its binder to apps). Exported so the shell can reach it, but guarded by the manifest permission
 * (INTERACT_ACROSS_USERS_FULL: shell and root only) and here: only uid 0 or 2000 with the one-time token the app
 * just generated is accepted.
 */
class VScreenBinderProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method != METHOD_BINDER) return null
        val uid = Binder.getCallingUid()
        if (uid != 0 && uid != 2000) return null
        val binder = extras?.getBinder(EXTRA_BINDER) ?: return null
        val ok = VScreen.onHelperBinder(arg.orEmpty(), binder)
        return Bundle().apply { putBoolean(EXTRA_OK, ok) }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        const val METHOD_BINDER = "binder"
        const val EXTRA_BINDER = "binder"
        const val EXTRA_OK = "ok"
        fun authority(packageName: String) = "$packageName.vscreen"
    }
}
