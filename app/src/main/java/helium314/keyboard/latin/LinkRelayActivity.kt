// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Process
import helium314.keyboard.latin.utils.Log

/**
 * Opens links of an app that is only in the private space (Instagram) from the main profile, where Android does not
 * pass them across. In the main profile it gets the link (Keyarchy chosen in Android's settings to open instagram.com
 * links), puts it in the clipboard, which the private space shares, and starts itself in the private space (unlocking
 * it first if needed); there, started as an app, it reads the link from the clipboard and opens it, in the app of the
 * private space. Without a private space, or Keyarchy in it, the link goes to the browser. No screen; not in the list
 * of the launcher mode.
 */
class LinkRelayActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val link = intent?.takeIf { it.action == Intent.ACTION_VIEW }?.data ?: return // in the private space: on focus
        relay(link)
        finish()
    }

    // the clipboard can be read only with the focus
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || isFinishing) return
        openFromClipboard()
        finish()
    }

    private fun relay(link: Uri) {
        val privateSpace = AppLauncherMode.privateProfile(this)
        if (privateSpace == null || privateSpace == Process.myUserHandle()) return openInBrowser(link)
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(CLIP_LABEL, link.toString()))
        try {
            AppLauncherMode.launchInProfile(applicationContext, ComponentName(this, LinkRelayActivity::class.java), privateSpace)
        } catch (e: Exception) {
            // Keyarchy is not installed in the private space
            Log.w(TAG, "can't pass the link to the private space", e)
            openInBrowser(link)
        }
    }

    private fun openFromClipboard() {
        val clipboard = getSystemService(ClipboardManager::class.java)
        val clip = clipboard.primaryClip ?: return
        val description = clip.description
        if (description.label != CLIP_LABEL || System.currentTimeMillis() - description.timestamp > MAX_AGE_MS) return
        val link = clip.getItemAt(0)?.text?.toString() ?: return
        clipboard.clearPrimaryClip()
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            Log.w(TAG, "can't open the link", e)
        }
    }

    /** the browser, not this activity again */
    private fun openInBrowser(link: Uri) {
        val intent = Intent(Intent.ACTION_VIEW, link).addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val browser = packageManager.resolveActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")), 0)
            ?.activityInfo?.packageName?.takeIf { it != packageName && it != "android" }
        try {
            startActivity(if (browser != null) intent.setPackage(browser) else Intent.createChooser(intent, null))
        } catch (e: Exception) {
            Log.w(TAG, "can't open the link", e)
        }
    }

    private companion object {
        const val TAG = "LinkRelayActivity"
        const val CLIP_LABEL = "org.ferrao.homekey.link"
        /** a link left in the clipboard longer ago is not opened: the private space may have taken a while to unlock */
        const val MAX_AGE_MS = 90_000L
    }
}
