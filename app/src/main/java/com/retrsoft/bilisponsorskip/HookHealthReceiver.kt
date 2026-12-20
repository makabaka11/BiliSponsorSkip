package com.retrsoft.bilisponsorskip

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

/** Persists the latest hook-install health snapshot sent by each hooked Bilibili host. */
class HookHealthReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        android.util.Log.w(TAG, "onReceive action=${intent?.action}")
        if (intent?.action != SettingsContract.ACTION_HOOK_HEALTH_UPDATE) return
        val raw = intent.getStringExtra(SettingsContract.EXTRA_HOOK_HEALTH_JSON) ?: return
        if (raw.length > MAX_SNAPSHOT_LENGTH) return
        val snapshot = HookHealthSnapshot.fromJson(raw)
        if (snapshot == null) {
            android.util.Log.w(TAG, "Rejected unreadable hook health snapshot (${raw.length} chars)")
            return
        }
        android.util.Log.w(TAG, "Received hook health ${snapshot.hostPackage} ${snapshot.percent}%")
        val declaredHost = intent.getStringExtra(SettingsContract.EXTRA_HOOK_HEALTH_HOST_PACKAGE)
        if (declaredHost != snapshot.hostPackage || snapshot.hostPackage !in SettingsContract.TARGET_PACKAGES) return
        val sourcePackages = if (Build.VERSION.SDK_INT >= 34) {
            buildSet {
                sentFromPackage?.let(::add)
                context.packageManager.getPackagesForUid(sentFromUid)?.let(::addAll)
            }
        } else {
            emptySet()
        }
        if (sourcePackages.isNotEmpty() && snapshot.hostPackage !in sourcePackages) {
            Log.w(TAG, "Ignored hook health snapshot from $sourcePackages claiming ${snapshot.hostPackage}")
            return
        }
        val preferences = context.getSharedPreferences(
            "${context.packageName}_preferences",
            Context.MODE_PRIVATE,
        )
        val committed = preferences.edit()
            .putString(SettingsContract.hookHealthKey(snapshot.hostPackage), raw)
            .commit()
        Log.d(TAG, "Stored hook health for ${snapshot.hostPackage}: ${snapshot.passed}/${snapshot.total} committed=$committed")
    }

    private companion object {
        const val TAG = "BiliSponsorSkipHookHealth"
        const val MAX_SNAPSHOT_LENGTH = 32 * 1024
    }
}
