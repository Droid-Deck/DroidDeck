package com.droiddeck.launcher.gameport.core.install

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/install/GamePortNotifications.kt

import android.app.Notification
import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.os.Bundle
import androidx.annotation.DrawableRes
import com.droiddeck.launcher.gameport.core.device.DeviceProfile
import com.droiddeck.launcher.gameport.di.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The one place that starts every notification of GamePort, so that the same notification is the same on every headset and what a headset needs is written once.
 *
 * - **The small icon is GamePort's own** ([icon]). An icon taken from Android (`android.R.drawable`) is stored with the app's package and cannot be found by the process of a headset's
 *   notification centre, which draws a question mark.
 * - **Extras every device carries.** PICO OS drops, without a word and without a counter, every notification of an ordinary app that has no `notification_type` text in its extras (it is
 *   enqueued and never posted, whatever the permission says), and its notification centre shows one as a pop-up when `notification_isheadsup` is "1". Both read in the system's own code on
 *   a Pico 4 Ultra. They are plain text that Android and the other headsets never read, so they go on every device and the notifications of the others stay what they were.
 * - **A picture as the small icon, where the system draws that one as it is** ([com.droiddeck.launcher.gameport.core.model.vr.VrPlatform.drawsSmallNotificationIconAsGiven]): a Pico shows no large picture, and
 *   Android elsewhere keeps only the shape of a small icon, so the picture goes there only on a system that says so. Everywhere else it is the large picture the caller sets, as always.
 *
 * What a notification says (title, text, intents, category, priority) stays with the caller.
 *
 * Cases (device -> what changes; the platform decides through [com.droiddeck.launcher.gameport.core.model.vr.VrPlatform]):
 * | device                         | extras `notification_type` / `notification_isheadsup` | picture as small icon | group summary and group | alert posted again |
 * |--------------------------------|--------------------------------------------------------|-----------------------|-------------------------|--------------------|
 * | PICO headset                   | added / added for an alert                              | yes                   | none                    | no                 |
 * | Meta Quest                     | added (ignored by Meta)                                 | no (large picture)    | yes                     | yes                |
 * | other headset, phone, tablet   | added (ignored)                                         | no (large picture)    | yes                     | yes                |
 */
@Singleton
class GamePortNotifications @Inject constructor(
    @ApplicationContext private val context: Context,
    private val device: DeviceProfile,
) {
    /** Whether the picture of a notification is its small icon on this device, and not its large picture (see [builder]). */
    val pictureIsSmallIcon: Boolean get() = device.vrPlatform?.drawsSmallNotificationIconAsGiven == true

    /** Whether the notifications of a game are gathered in a group on this device (see [com.droiddeck.launcher.gameport.core.model.vr.VrPlatform.groupsNotifications]); true on a device that is no headset. */
    val groups: Boolean get() = device.vrPlatform?.groupsNotifications ?: true

    /** Whether an alert is posted again, silently, for the system to draw it again (see [com.droiddeck.launcher.gameport.core.model.vr.VrPlatform.repostsAlerts]); true on a device that is no headset. */
    val repostsAlerts: Boolean get() = device.vrPlatform?.repostsAlerts ?: true

    /**
     * A builder for [channel] with GamePort's small [icon] and the extras above. [headsUp]: it is an alert, to be shown as a pop-up and not only listed (an achievement, the memory that was
     * freed, a new Android version), never a line of status. [picture]: what the notification is about, when it has one, offered to the headsets that draw the small icon as it is.
     * [color]: the colour Android gives the small icon.
     */
    fun builder(channel: String, @DrawableRes icon: Int, headsUp: Boolean = false, picture: Bitmap? = null, color: Int? = null): Notification.Builder {
        val asIcon = picture != null && pictureIsSmallIcon
        return Notification.Builder(context, channel)
            .setSmallIcon(if (asIcon) Icon.createWithBitmap(picture) else Icon.createWithResource(context, icon))
            .addExtras(Bundle().apply {
                putString(TYPE_KEY, TYPE_VALUE)
                if (headsUp) putString(HEADS_UP_KEY, "1")
            })
            .also { builder -> color?.let(builder::setColor) }
    }

    private companion object {
        const val TYPE_KEY = "notification_type"
        const val TYPE_VALUE = "1"
        const val HEADS_UP_KEY = "notification_isheadsup"
    }
}
