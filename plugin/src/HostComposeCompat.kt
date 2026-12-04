@file:JvmName("HostComposeCompat")

package automix

import androidx.compose.ui.MotionDurationScale

internal object SaltScrollMotionDurationScale : MotionDurationScale {
    override val scaleFactor: Float = 1f
}

internal fun retainSaltUiSlots(slotIds: MutableCollection<Any?>, contentType: (Any?) -> Any?) {
    val counts = HashMap<Any?, Int>()
    for (slot in slotIds.toList()) {
        val type = contentType(slot)
        val count = counts.getOrDefault(type, 0)
        if (count == 7) slotIds.remove(slot)
        else counts[type] = count + 1
    }
}
