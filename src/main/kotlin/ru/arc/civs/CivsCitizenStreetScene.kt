package ru.arc.civs

import ru.arc.paper.npc.PacketNpcPose

/** Brief gestures at the current feet. The normal navigation frame owns the actual turn. */
internal enum class CitizenStreetAction { PEEKABOO, MORNING, WAVE, SUNSET, RAIN }

internal fun citizenStreetAction(child: Boolean, shelteredRain: Boolean, time: Long) = when {
    time in 12_000L..23_000L -> null
    child -> CitizenStreetAction.PEEKABOO
    shelteredRain -> CitizenStreetAction.RAIN
    time in 10_000L until 12_000L -> CitizenStreetAction.SUNSET
    time < 2_500L || time > 23_000L -> CitizenStreetAction.MORNING
    else -> CitizenStreetAction.WAVE
}

internal class CitizenStreetScene(val action: CitizenStreetAction, val startedAt: Int, val viewer: CitizenPoint) {
    private var beat = -1

    fun finished(tick: Int): Boolean = tick - startedAt !in 0 until
        (if (action == CitizenStreetAction.PEEKABOO) 80 else 60)

    fun enteringBeat(tick: Int) = beat != (tick - startedAt) / 20

    fun perform(actor: CitizenActor, tick: Int, yaw: Float, pitch: Float) {
        val next = (tick - startedAt) / 20
        val changed = next != beat
        beat = next
        actor.streetScene = this
        actor.lookYaw = yaw
        actor.lookPitch = pitch
        when (action) {
            CitizenStreetAction.PEEKABOO -> when (beat) {
                1 -> {
                    actor.npc.pose = PacketNpcPose.CROUCHING
                    actor.lookPitch = 48f
                }
                3 -> if (changed) actor.npc.swingMainHand()
            }
            CitizenStreetAction.MORNING -> if (beat == 1) actor.lookPitch = 31f
            CitizenStreetAction.WAVE -> if (beat == 1 && changed) actor.npc.swingOffHand()
            CitizenStreetAction.SUNSET -> when (beat) {
                0 -> actor.lookPitch = -32f
                2 -> if (changed) actor.npc.swingOffHand()
            }
            CitizenStreetAction.RAIN -> when (beat) {
                0 -> actor.lookPitch = -27f
                1 -> {
                    if (changed) actor.npc.swingOffHand()
                    actor.lookPitch = 20f
                }
            }
        }
    }
}

/** Give priority to work, a lesson, a meal or sleep. Only an eligible idle update can reclaim the scene. */
internal fun CitizenActor.releaseStreetScene(): CitizenStreetScene? {
    val scene = streetScene ?: return null
    streetScene = null
    lookYaw = null
    lookPitch = 0f
    if (scene.action == CitizenStreetAction.RAIN && idleRemark?.key == "workers.street-rain") idleRemark = null
    if (npc.isValid && npc.pose == PacketNpcPose.CROUCHING) npc.pose = PacketNpcPose.STANDING
    return scene
}
