package com.example.gemini.data.permissions

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.example.gemini.SafeComponentActivity

/**
 * Transparent runtime-permission bridge so background voice requests (e.g. Photos, Contacts, SMS, Call Logs)
 * present Android's 1-tap system Allow dialog cleanly instead of dropping the user into App Info settings.
 */
class PermissionRequestActivity : SafeComponentActivity() {

    companion object {
        const val EXTRA_REQUEST_ID = "req_id"
        const val EXTRA_TYPE = "perm_type"
        const val EXTRA_PERMISSION = "manifest_perm"
    }

    private var requestId: Long = -1L
    private var permissionType: AuraPermissionGate.PermissionType? = null
    private var manifestPerm: String? = null

    private val launcher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val type = permissionType
        val req = type?.let {
            AuraPermissionGate.takeAwaitingRuntimeRequest(requestId, it)
        }
        val effectiveGranted = granted || (type != null && AuraPermissionGate.isGranted(this, type))
        if (!effectiveGranted && manifestPerm != null &&
            !ActivityCompat.shouldShowRequestPermissionRationale(this, manifestPerm!!)
        ) {
            // Permanently denied ("Don't ask again"): open App Info once so user can toggle it manually
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
        if (req != null) {
            AuraPermissionGate.onRuntimeResult(applicationContext, req, effectiveGranted)
        }
        finish()
        overridePendingTransition(0, 0)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestId = intent?.getLongExtra(EXTRA_REQUEST_ID, -1L) ?: -1L
        val typeName = intent?.getStringExtra(EXTRA_TYPE)
        permissionType = typeName?.let { runCatching { AuraPermissionGate.PermissionType.valueOf(it) }.getOrNull() }
        manifestPerm = intent?.getStringExtra(EXTRA_PERMISSION)

        val perm = manifestPerm ?: permissionType?.manifestPermission
        val type = permissionType
        if (perm.isNullOrBlank() || type == null) {
            finish()
            return
        }
        if (ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED ||
            AuraPermissionGate.isGranted(this, type)
        ) {
            AuraPermissionGate.takeAwaitingRuntimeRequest(requestId, type)?.let {
                AuraPermissionGate.onRuntimeResult(applicationContext, it, true)
            }
            finish()
            return
        }
        launcher.launch(perm)
    }
}
