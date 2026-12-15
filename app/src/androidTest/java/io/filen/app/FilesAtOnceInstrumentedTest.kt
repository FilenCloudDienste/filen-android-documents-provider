package io.filen.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The provider's "files at once" sidecar: [parseFilesAtOnce] and [FilesAtOnceWatcher] picking up
 * the app's writes of transfers.json (in place, by atomic rename, delete-then-move, and removal).
 *
 * Needs a device/emulator (`./gradlew connectedAndroidTest`) for FileObserver; no session env vars,
 * and it never touches the provider's own filesDir.
 */
@RunWith(AndroidJUnit4::class)
class FilesAtOnceInstrumentedTest {
	private lateinit var dir: File
	private var watcher: FilesAtOnceWatcher? = null
	private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

	// Every cap the watcher applies, in order.
	private val applied = LinkedBlockingQueue<UInt>()

	private companion object {
		private const val EVENT_TIMEOUT_MS = 5_000L
	}

	@Before
	fun setUp() {
		val ctx = InstrumentationRegistry.getInstrumentation().targetContext
		dir = File(ctx.cacheDir, "filesAtOnceTest").apply {
			deleteRecursively()
			mkdirs()
		}
	}

	@Test
	fun parsesTheSidecar() {
		assertEquals(3u, parseFilesAtOnce(null))
		assertEquals(3u, parseFilesAtOnce(""))
		assertEquals(3u, parseFilesAtOnce("garbage"))
		assertEquals(3u, parseFilesAtOnce("[]"))
		assertEquals(3u, parseFilesAtOnce("{}"))
		assertEquals(3u, parseFilesAtOnce("""{"maxConcurrentFiles":"6"}"""))
		assertEquals(3u, parseFilesAtOnce("""{"maxConcurrentFiles":null}"""))
		assertEquals(3u, parseFilesAtOnce("""{"maxConcurrentFiles":true}"""))
		assertEquals(3u, parseFilesAtOnce("""{"maxConcurrentFiles":1.5}"""))
		assertEquals(3u, parseFilesAtOnce("""{"maxConcurrentFiles":-1}"""))
		assertEquals(3u, parseFilesAtOnce("""{"maxConcurrentFiles":4294967296}"""))
		assertEquals(0u, parseFilesAtOnce("""{"maxConcurrentFiles":0}"""))
		assertEquals(1u, parseFilesAtOnce("""{"maxConcurrentFiles":1}"""))
		assertEquals(6u, parseFilesAtOnce("""{"maxConcurrentFiles":6,"other":true}"""))
		assertEquals(4294967295u, parseFilesAtOnce("""{"maxConcurrentFiles":4294967295}"""))
	}

	@Test
	fun watcherFollowsRewrites() {
		val file = File(dir, TRANSFERS_FILE)

		// Missing at start -> the default, set explicitly.
		startWatcher()
		assertEquals(3u, next())

		// Atomic rename (MOVED_TO), the way the app writes it.
		val tmp = File(dir, "$TRANSFERS_FILE.tmp")
		tmp.writeText("""{"maxConcurrentFiles":6}""")
		assertEquals(true, tmp.renameTo(file))
		assertEquals(6u, nextMatching(6u))

		// In-place rewrite (CLOSE_WRITE).
		file.writeText("""{"maxConcurrentFiles":0}""")
		assertEquals(0u, nextMatching(0u))

		// Removed (logout) -> back to the default.
		assertEquals(true, file.delete())
		assertEquals(3u, nextMatching(3u))
	}

	@Test
	fun deleteThenMoveAppliesOnlyTheFinalValue() {
		val file = File(dir, TRANSFERS_FILE)
		file.writeText("""{"maxConcurrentFiles":6}""")
		startWatcher()
		assertEquals(6u, next())

		// The app's atomic write: delete, then move the new file in, well inside the reload window.
		val tmp = File(dir, "$TRANSFERS_FILE.tmp")
		tmp.writeText("""{"maxConcurrentFiles":2}""")
		assertEquals(true, file.delete())
		assertEquals(true, tmp.renameTo(file))

		assertEquals(2u, next())
		// Never the default in between, and nothing after.
		assertNull(applied.poll(FILES_AT_ONCE_RELOAD_DELAY_MS * 5, TimeUnit.MILLISECONDS))
	}

	private fun startWatcher() {
		watcher = FilesAtOnceWatcher(dir, scope) { applied.put(it) }.also { it.start() }
	}

	private fun next(): UInt? = applied.poll(EVENT_TIMEOUT_MS, TimeUnit.MILLISECONDS)

	// An in-place write can fire more than one event (and the read can land mid-write), so skip
	// intermediate values until the expected one arrives.
	private fun nextMatching(expected: UInt): UInt? {
		val deadline = System.currentTimeMillis() + EVENT_TIMEOUT_MS
		while (true) {
			val left = deadline - System.currentTimeMillis()
			if (left <= 0) return null
			val value = applied.poll(left, TimeUnit.MILLISECONDS) ?: return null
			if (value == expected) return value
		}
	}

	@After
	fun tearDown() {
		watcher?.stop()
		scope.cancel()
		dir.deleteRecursively()
	}
}
