package com.droiddeck.launcher.session.xr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class XrInteractionTest {
    private val head = Pose(Quat.IDENTITY, Vec3(0f, 1.6f, 0f))

    /** A panel 1 m ahead facing the user, 1 m wide and 0.6 m high. */
    private fun panel(kind: XrPanelKind = XrPanelKind.MENU, z: Float = -1f) =
        XrPanelState(kind, Pose(Quat.IDENTITY, Vec3(0f, 1.6f, z)), 1f, 0.6f)

    /** A controller at the head's height pointing straight ahead at ([x], [y]) on the panel's plane. */
    private fun aim(x: Float = 0f, y: Float = 0f, trigger: Float = 0f, squeeze: Float = 0f, stickY: Float = 0f,
                    buttons: Int = 0, active: Boolean = true) =
        XrHand(Pose(), Pose(Quat.IDENTITY, Vec3(x, 1.6f + y, 0f)), trigger, squeeze, 0f, stickY, buttons, active)

    private val idle = XrHand.IDLE

    @Test
    fun aRayHitsThePanelInItsPixels() {
        val panel = panel()
        val hit = panel.hit(aim(0.25f, 0.15f).aim)
        assertNotNull(hit)
        assertEquals(1f, hit!!.distance, 1e-4f)
        assertEquals(panel.pixelWidth * 0.75f, panel.pixelX(hit.x), 0.5f)
        assertEquals(panel.pixelHeight * 0.25f, panel.pixelY(hit.y), 0.5f)
        assertNull(panel.hit(aim(0.7f).aim))
    }

    @Test
    fun aPanelBehindTheControllerOrSeenFromBehindIsMissed() {
        assertNull(panel(z = 1f).hit(aim().aim))
        val turned = XrPanelState(XrPanelKind.MENU, Pose(Quat.yaw(Math.PI.toFloat()), Vec3(0f, 1.6f, -1f)), 1f, 0.6f)
        assertNull(turned.hit(aim().aim))
    }

    @Test
    fun theNearestPanelTakesTheRay() {
        val far = panel(z = -2f)
        val near = panel(z = -1f)
        val out = XrInteraction().update(head, listOf(aim(trigger = 0f), idle), listOf(far, near), 0.014f)
        assertTrue(out.cursors.containsKey(near))
        assertFalse(out.cursors.containsKey(far))
    }

    @Test
    fun onlyTheControllerPointingAtAPanelIsTakenFromTheGame() {
        val panel = panel()
        val away = XrHand(Pose(), Pose(Quat.yaw(Math.PI.toFloat()), Vec3(0f, 1.6f, 0f)), 0f, 0f, 0f, 0f, 0, true)
        val out = XrInteraction().update(head, listOf(away, aim()), listOf(panel), 0.014f)
        assertFalse(out.masks[0])
        assertEquals(0f, out.lasers[0], 0f)
        assertTrue(out.masks[1])
        assertEquals(1f, out.lasers[1], 1e-4f)
    }

    @Test
    fun theTriggerPressesMovesAndReleases() {
        val panel = panel()
        val interaction = XrInteraction()
        val down = interaction.update(head, listOf(aim(0f, 0f, trigger = 0.9f), idle), listOf(panel), 0.014f)
        assertTrue(down.events.single() is XrPointerEvent.Down)
        val moved = interaction.update(head, listOf(aim(0.1f, 0f, trigger = 0.5f), idle), listOf(panel), 0.014f)
        assertTrue(moved.events.single() is XrPointerEvent.Move)
        assertTrue(moved.masks[0])
        val up = interaction.update(head, listOf(aim(0.1f, 0f, trigger = 0.1f), idle), listOf(panel), 0.014f)
        val release = up.events.single() as XrPointerEvent.Up
        assertEquals(panel.pixelWidth * 0.6f, release.x, 0.5f)
    }

    @Test
    fun aHeldPressFollowsTheRayOffThePanelAndAlostControllerCancels() {
        val panel = panel()
        val interaction = XrInteraction()
        interaction.update(head, listOf(aim(trigger = 0.9f), idle), listOf(panel), 0.014f)
        val off = interaction.update(head, listOf(aim(0.9f, trigger = 0.9f), idle), listOf(panel), 0.014f)
        assertTrue((off.events.single() as XrPointerEvent.Move).x >= panel.pixelWidth - 0.5f)
        assertTrue(off.masks[0])
        val lost = interaction.update(head, listOf(aim(active = false), idle), listOf(panel), 0.014f)
        assertTrue(lost.events.single() is XrPointerEvent.Cancel)
    }

    @Test
    fun theStickScrollsAndBGoesBack() {
        val panel = panel()
        val interaction = XrInteraction()
        val scroll = interaction.update(head, listOf(aim(stickY = 1f), idle), listOf(panel), 0.1f)
        assertTrue((scroll.events.single() as XrPointerEvent.Scroll).amount > 0f)
        val back = interaction.update(head, listOf(aim(buttons = XrHostLayout.SECONDARY_CLICK), idle), listOf(panel), 0.014f)
        assertTrue(back.events.single() is XrPointerEvent.Back)
        val held = interaction.update(head, listOf(aim(buttons = XrHostLayout.SECONDARY_CLICK), idle), listOf(panel), 0.014f)
        assertTrue(held.events.isEmpty())
    }

    @Test
    fun gripCarriesThePanelAndTheStickPushesItAway() {
        val panel = panel()
        val interaction = XrInteraction()
        interaction.update(head, listOf(aim(squeeze = 0.9f), idle), listOf(panel), 0.014f)
        interaction.update(head, listOf(aim(0.3f, 0.1f, squeeze = 0.9f), idle), listOf(panel), 0.014f)
        assertEquals(0.3f, panel.pose.position.x, 1e-4f)
        assertEquals(1.7f, panel.pose.position.y, 1e-4f)
        val before = panel.pose.position.z
        repeat(10) { interaction.update(head, listOf(aim(0.3f, 0.1f, squeeze = 0.9f, stickY = 1f), idle), listOf(panel), 0.1f) }
        assertTrue(panel.pose.position.z < before)
        repeat(200) { interaction.update(head, listOf(aim(0.3f, 0.1f, squeeze = 0.9f, stickY = 1f), idle), listOf(panel), 0.1f) }
        assertTrue((panel.pose.position - Vec3(0.3f, 1.7f, 0f)).length <= XrUnits.MAX_DISTANCE + 1e-3f)
        val dropped = interaction.update(head, listOf(aim(0.3f, 0.1f), idle), listOf(panel), 0.014f)
        assertTrue(dropped.events.single() is XrPointerEvent.Moved)
        val facingHead = panel.pose.orientation.rotate(Vec3(0f, 0f, 1f))
        val toHead = (head.position - panel.pose.position).let { Vec3(it.x, 0f, it.z).normalized() }
        assertEquals(1f, facingHead dot toHead, 1e-3f)
    }

    @Test
    fun theBottomBarCarriesThePanelButItsButtonIsClicked() {
        val panel = panel()
        val interaction = XrInteraction()
        val barY = -0.3f + XrUnits.BAR_METRES / 2f
        val bar = interaction.update(head, listOf(aim(0.1f, barY, trigger = 0.9f), idle), listOf(panel), 0.014f)
        assertTrue(bar.events.isEmpty())
        interaction.update(head, listOf(aim(0.2f, barY, trigger = 0.9f), idle), listOf(panel), 0.014f)
        assertEquals(0.1f, panel.pose.position.x, 1e-4f)
        interaction.update(head, listOf(aim(0.2f, barY), idle), listOf(panel), 0.014f)

        val chat = panel(XrPanelKind.PET_CHAT)
        val button = XrInteraction().update(head, listOf(aim(-0.48f, barY, trigger = 0.9f), idle), listOf(chat), 0.014f)
        assertTrue(button.events.single() is XrPointerEvent.Down)

        val menu = panel()
        val noButton = XrInteraction().update(head, listOf(aim(-0.48f, barY, trigger = 0.9f), idle), listOf(menu), 0.014f)
        assertTrue(noButton.events.isEmpty())
    }

    @Test
    fun theCornerResizesWithTheTopLeftCornerFixed() {
        val panel = panel()
        val interaction = XrInteraction()
        interaction.update(head, listOf(aim(0.48f, -0.28f, trigger = 0.9f), idle), listOf(panel), 0.014f)
        assertEquals(1f, panel.width, 1e-4f)
        assertEquals(0.6f, panel.height, 1e-4f)
        interaction.update(head, listOf(aim(0.78f, -0.48f, trigger = 0.9f), idle), listOf(panel), 0.014f)
        assertEquals(1.3f, panel.width, 1e-3f)
        assertEquals(0.8f, panel.height, 1e-3f)
        assertEquals(-0.5f, panel.pose.position.x - panel.width / 2f, 1e-3f)
        assertEquals(1.9f, panel.pose.position.y + panel.height / 2f, 1e-3f)
        interaction.update(head, listOf(aim(-2f, 2f, trigger = 0.9f), idle), listOf(panel), 0.014f)
        assertEquals(XrUnits.MIN_METRES, panel.width, 1e-4f)
        assertEquals(XrUnits.MIN_METRES, panel.height, 1e-4f)
        val done = interaction.update(head, listOf(aim(-2f, 2f), idle), listOf(panel), 0.014f)
        assertTrue(done.events.single() is XrPointerEvent.Resized)
    }

    @Test
    fun thePetHeadClicksOrIsDragged() {
        val head0 = XrPanelState(XrPanelKind.PET_HEAD, Pose(Quat.IDENTITY, Vec3(0f, 1.6f, -1f)), 0.12f, 0.12f)
        val interaction = XrInteraction()
        interaction.update(head, listOf(aim(trigger = 0.9f), idle), listOf(head0), 0.014f)
        val click = interaction.update(head, listOf(aim(), idle), listOf(head0), 0.014f)
        assertTrue(click.events.single() is XrPointerEvent.Click)

        interaction.update(head, listOf(aim(trigger = 0.9f), idle), listOf(head0), 0.014f)
        interaction.update(head, listOf(aim(0.05f, trigger = 0.9f), idle), listOf(head0), 0.014f)
        interaction.update(head, listOf(aim(0.2f, trigger = 0.9f), idle), listOf(head0), 0.014f)
        assertEquals(0.2f, head0.pose.position.x, 1e-3f)
        val dropped = interaction.update(head, listOf(aim(0.2f), idle), listOf(head0), 0.014f)
        assertTrue(dropped.events.single() is XrPointerEvent.Moved)
    }

    @Test
    fun aClosingPanelLetsGo() {
        val panel = panel()
        val interaction = XrInteraction()
        interaction.update(head, listOf(aim(trigger = 0.9f), idle), listOf(panel), 0.014f)
        val out = XrInteractionOut()
        interaction.release(panel, out)
        assertTrue(out.events.single() is XrPointerEvent.Cancel)
        assertFalse(interaction.holding(panel))
    }

    @Test
    fun aReleaseAimedAwayFromThePanelCancels() {
        val panel = panel()
        val interaction = XrInteraction()
        interaction.update(head, listOf(aim(trigger = 0.9f), idle), listOf(panel), 0.014f)
        val away = XrHand(Pose(), Pose(Quat.yaw(Math.PI.toFloat()), Vec3(0f, 1.6f, 0f)), 0f, 0f, 0f, 0f, 0, true)
        val out = interaction.update(head, listOf(away, idle), listOf(panel), 0.014f)
        assertTrue(out.events.single() is XrPointerEvent.Cancel)
    }

    @Test
    fun aPanelOneControllerHoldsCannotBeTakenByTheOther() {
        val panel = panel()
        val interaction = XrInteraction()
        interaction.update(head, listOf(aim(0.48f, -0.28f, trigger = 0.9f), idle), listOf(panel), 0.014f)
        interaction.update(head, listOf(aim(0.48f, -0.28f, trigger = 0.9f), aim(squeeze = 0.9f)), listOf(panel), 0.014f)
        val out = interaction.update(head, listOf(aim(0.48f, -0.28f, trigger = 0.9f), aim(0.3f, squeeze = 0.9f)), listOf(panel), 0.014f)
        assertEquals(0f, panel.pose.position.x, 1e-3f)
        assertTrue(out.events.isEmpty())
    }

    @Test
    fun losingFocusCancelsAndAButtonStillHeldNeedsANewPress() {
        val panel = panel()
        val interaction = XrInteraction()
        interaction.update(head, listOf(aim(trigger = 0.9f), idle), listOf(panel), 0.014f)
        val out = XrInteractionOut()
        interaction.cancel(out)
        assertTrue(out.events.single() is XrPointerEvent.Cancel)
        assertFalse(interaction.holding(panel))
        val stillHeld = interaction.update(head, listOf(aim(trigger = 0.9f), idle), listOf(panel), 0.014f)
        assertTrue(stillHeld.events.isEmpty())
        interaction.update(head, listOf(aim(), idle), listOf(panel), 0.014f)
        val pressed = interaction.update(head, listOf(aim(trigger = 0.9f), idle), listOf(panel), 0.014f)
        assertTrue(pressed.events.single() is XrPointerEvent.Down)
    }

    @Test
    fun bothControllersPressOnePanelAtOnce() {
        val panel = panel()
        val interaction = XrInteraction()
        val first = interaction.update(head, listOf(aim(-0.2f, trigger = 0.9f), aim(0.2f)), listOf(panel), 0.014f)
        assertEquals(2, first.cursors.getValue(panel).size)
        assertEquals(0, (first.events.single() as XrPointerEvent.Down).hand)
        val second = interaction.update(head, listOf(aim(-0.2f, trigger = 0.9f), aim(0.2f, trigger = 0.9f)), listOf(panel), 0.014f)
        assertEquals(1, (second.events.single() as XrPointerEvent.Down).hand)
        val up = interaction.update(head, listOf(aim(-0.2f, trigger = 0.9f), aim(0.2f)), listOf(panel), 0.014f)
        assertEquals(1, (up.events.single() as XrPointerEvent.Up).hand)
    }

    @Test
    fun lettingGoOfThePetHeadOffItIsNoClick() {
        val pet = XrPanelState(XrPanelKind.PET_HEAD, Pose(Quat.IDENTITY, Vec3(0f, 1.6f, -1f)), 0.12f, 0.12f)
        val interaction = XrInteraction()
        interaction.update(head, listOf(aim(trigger = 0.9f), idle), listOf(pet), 0.014f)
        val away = XrHand(Pose(), Pose(Quat.yaw(Math.PI.toFloat()), Vec3(0f, 1.6f, 0f)), 0f, 0f, 0f, 0f, 0, true)
        val out = interaction.update(head, listOf(away, idle), listOf(pet), 0.014f)
        assertTrue(out.events.isEmpty())
        assertFalse(interaction.holding(pet))
    }
}
