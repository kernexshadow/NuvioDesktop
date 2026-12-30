package com.nuvio.app.features.player.desktop

import com.nuvio.app.features.player.PlayerControlInfoSection
import com.nuvio.app.features.player.PlayerControlPartyMember
import com.nuvio.app.features.player.PlayerControlPartyState
import com.nuvio.app.features.player.PlayerControlSubtitleOptionItem
import com.nuvio.app.features.player.PlayerControlsState
import java.awt.BorderLayout
import java.awt.Dimension
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JFrame
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Runs the real player, bridge and controls page in a window and reads back what the page shows. */
class MacControlsEmojiProbeTest {
    private val expectBroken = System.getenv("EXPECT_BROKEN") == "true"

    @Test
    fun wholeEmoji() = check("whole-emoji", state("Addon \uD83C\uDFAC", "\uD83C\uDFAC"), broken = false)

    @Test
    fun streamTextWithHalfAnEmoji() = check("half-emoji-stream", state("Addon \uD83C", "A"), broken = expectBroken)

    @Test
    fun profileInitialWithHalfAnEmoji() = check("half-emoji-profile", state("Addon", "\uD83C"), broken = expectBroken)

    private fun state(description: String, initial: String) = PlayerControlsState(
        title = "Probe title",
        showOpeningOverlay = true,
        openingTitle = "Probe title",
        openingMessage = "Fetching torrent metadata",
        streamInfoSections = listOf(
            PlayerControlInfoSection(title = "Source", name = "Probe addon", description = description),
        ),
        subtitleOptionItems = listOf(PlayerControlSubtitleOptionItem(id = "1", title = "English")),
        party = PlayerControlPartyState(profile = PlayerControlPartyMember(name = "Probe", initial = initial)),
    )

    private fun check(name: String, state: PlayerControlsState, broken: Boolean) {
        if (DesktopHostOs.current != DesktopHostOs.MACOS || System.getenv("EXPECT_BROKEN") == null) return
        val seen = AtomicReference("no message from the page")
        val host = NativePlayerHost()
        val controller = NativePlayerController(
            host = host,
            nativeCreate = { view, source, headers, lavf, play, position, fraction, url, decoder, rtx, hdr, sink ->
                NativePlayerBridge.ensureLoaded()
                val probeSink = object : NativePlayerEventSink {
                    override fun onPlayerEvent(type: String, value: Double) {
                        if (type.startsWith("probe:")) {
                            seen.set(URLDecoder.decode(type.removePrefix("probe:"), "UTF-8"))
                        } else {
                            sink.onPlayerEvent(type, value)
                        }
                    }

                    override fun onPlayerLog(prefix: String, level: Int, text: String) = sink.onPlayerLog(prefix, level, text)
                }
                NativePlayerBridge.create(
                    view, source, headers, lavf, play, position, fraction, probePage(url), decoder, rtx, hdr, probeSink,
                )
            },
        )
        lateinit var frame: JFrame
        SwingUtilities.invokeAndWait {
            frame = JFrame("probe").apply {
                layout = BorderLayout()
                add(host.apply { preferredSize = Dimension(960, 540) }, BorderLayout.CENTER)
                pack()
                isVisible = true
            }
            controller.updateControls(state)
            controller.attach(
                sourceUrl = "file:///nonexistent-probe.mp4",
                sourceHeaders = emptyMap(),
                playWhenReady = false,
                initialPositionMs = 0L,
                decoderPriority = 0,
                nvidiaRtxSuperResolutionEnabled = false,
                onError = { println("PROBE_PLAYER_ERROR $it") },
            )
        }
        val shown = "Probe title|SOURCEProbe addon"
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(if (broken) 25 else 60)
        while (System.nanoTime() < deadline && !seen.get().startsWith(shown)) Thread.sleep(200)
        val result = seen.get()
        println("PROBE_RESULT $name => $result")
        SwingUtilities.invokeAndWait { controller.releaseBeforeNavigation {} }
        Thread.sleep(1_000)
        SwingUtilities.invokeAndWait { frame.dispose() }

        if (broken) {
            // The page is alive and answering, but still on its default values.
            assertEquals("||0||false", result)
        } else {
            assertTrue(result.startsWith(shown), result)
            assertTrue(result.endsWith("|1|Fetching torrent metadata|true"), result)
        }
    }

    /** The app's own page, plus a script that reports what it shows. */
    private fun probePage(url: String): String {
        val source = File(URI(url)).parentFile
        val target = File(source.parentFile, "probe-page").apply { deleteRecursively() }
        source.copyRecursively(target)
        val page = target.resolve("controls.html")
        page.writeText(
            page.readText().replace(
                "<script src=\"controls.js\"></script>",
                """
                <script src="controls.js"></script>
                <script>
                setInterval(() => {
                  renderStreamInfoModal();
                  const report = [state.title || "", streamInfoContent.textContent,
                    (state.subtitleOptionItems || []).length, openingMessage.textContent,
                    state.showOpeningOverlay === true].join("|");
                  send("probe:" + encodeURIComponent(report));
                }, 250);
                </script>
                """.trimIndent(),
            ).also { check("probe:" in it) { "controls.js script tag not found" } },
        )
        return page.toURI().toASCIIString()
    }
}
