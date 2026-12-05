package com.nova.tv

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.SystemClock
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.pressKey
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

@OptIn(ExperimentalTestApi::class)
class OrbitAccessGateTest {
    @get:Rule val compose = createComposeRule()

    private fun passwordProtectedSettings(clock: () -> Long = SystemClock::elapsedRealtime): OrbitLocalSettings {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val directory = File(base.cacheDir, "orbit-gate-test").apply { mkdirs() }
        val context = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = directory
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                base.getSharedPreferences("orbit_gate_test_" + name, mode)
        }
        val credentials = DeviceCredentialStore(context)
        val settings = OrbitLocalSettings(context, credentials, clock)
        settings.enabled = true
        assertTrue(settings.setPassword("1234"))
        return settings
    }

    @Test fun remoteCanRetryAndUnlockWithoutLeavingPasswordOnScreen() {
        val settings = passwordProtectedSettings()
        var unlocked = false
        compose.setContent {
            val menu = remember { FocusRequester() }
            val field = remember { FocusRequester() }
            Box {
                Box(Modifier.testTag("gate-menu").focusRequester(menu).focusable())
                OrbitAccessGate(settings, field, menu) { unlocked = true }
            }
        }
        compose.onNodeWithTag("orbit-gate-password").assertIsFocused().performClick()
        compose.onNode(hasSetTextAction()).performTextInput("wrong")
        compose.onNodeWithTag("orbit-gate-verify").performClick()
        compose.onNodeWithTag("orbit-gate-error").assertIsDisplayed()
        assertFalse(unlocked)
        compose.onNodeWithTag("orbit-gate-password").performClick()
        compose.onNode(hasSetTextAction()).performTextClearance()
        compose.onNode(hasSetTextAction()).performTextInput("1234")
        compose.onNodeWithTag("orbit-gate-verify").performClick()
        compose.runOnIdle { assertTrue(unlocked) }
        assertTrue(settings.unlocked())
    }

    @Test fun gracePeriodOnlyRunsOutsideOrbitAndRestartsAfterReentry() {
        var now = 0L
        val settings = passwordProtectedSettings { now }
        settings.timeoutMinutes = 1
        assertFalse(settings.unlocked())
        assertTrue(settings.unlock("1234"))

        now += 180_000
        assertTrue(settings.unlocked())

        settings.leaveOrbit()
        now += 59_999
        settings.leaveOrbit()
        assertTrue(settings.unlocked())
        settings.enterOrbit()

        now += 180_000
        assertTrue(settings.unlocked())
        settings.leaveOrbit()
        now += 59_999
        assertTrue(settings.unlocked())
        now += 1
        assertFalse(settings.unlocked())
        assertFalse(settings.unlock("wrong"))
        assertTrue(settings.unlock("1234"))

        settings.timeoutMinutes = 5
        assertFalse(settings.unlocked())
    }
    @UnstableApi
    @Test fun switchedSourcePausesInBackgroundAndCannotResumeAfterOrbitExpires() {
        var now = 0L
        val settings = passwordProtectedSettings { now }
        settings.timeoutMinutes = 1
        assertTrue(settings.unlock("1234"))
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        compose.runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.STARTED }
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repository = MacCmsRepository(context)
        val episode = PlaybackEpisode("1", silentAudio())
        val video = RemoteVideo("site:1", "site", "Site", "1", "Example", "", "", "", "", "")
        lateinit var root: View
        compose.setContent {
            root = LocalView.current
            // The player already switched to a regular source and stays in Orbit.
            TvVideoPlayerScreen(
                repository = repository, video = video, episode = episode, videoTitle = video.title,
                lineName = "line", episodes = listOf(episode), orbitSelection = null,
                orbitNextResolver = null, orbitSession = null, orbitPlaybackLifecycle = owner.lifecycle,
                orbitPlaybackAllowed = { settings.unlocked() }, onAutoNext = {}, onSelectEpisode = {},
                onExit = {}, onSwitchSource = { _, _, _, _ -> }, onProgress = { _, _ -> }, onPause = {}
            )
        }
        compose.runOnIdle {
            val player = checkNotNull(findPlayerView(root.rootView)?.player)
            assertTrue(player.playWhenReady)
            settings.leaveOrbit()
            owner.lifecycle.currentState = Lifecycle.State.CREATED
            assertFalse(player.playWhenReady)
            now = 59_999
            owner.lifecycle.currentState = Lifecycle.State.STARTED
            assertTrue(player.playWhenReady)

            settings.enterOrbit()
            settings.leaveOrbit()
            owner.lifecycle.currentState = Lifecycle.State.CREATED
            now += 60_000
            owner.lifecycle.currentState = Lifecycle.State.STARTED
            assertFalse(player.playWhenReady)
        }
    }

    private fun findPlayerView(view: View): EpisodeAwarePlayerView? = when (view) {
        is EpisodeAwarePlayerView -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { findPlayerView(view.getChildAt(it)) }
        else -> null
    }

    private fun silentAudio(): String {
        val sampleRate = 8_000
        val dataSize = sampleRate * 10
        val wav = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + dataSize).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(sampleRate).putInt(sampleRate)
            .putShort(1).putShort(8).put("data".toByteArray()).putInt(dataSize)
            .put(ByteArray(dataSize) { 0x80.toByte() }).array()
        return "data:audio/wav;base64,${Base64.encodeToString(wav, Base64.NO_WRAP)}"
    }

}
