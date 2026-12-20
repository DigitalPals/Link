package nl.digitalpals.link.store

import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Where the small JSON caches (recents, favourites) are written. The app's [serial]
 * writer runs every write on one background thread in the order they were asked for,
 * so the main thread never waits on the disk and a clear() never races a save() asked
 * for before it. [flush] waits for queued work (used on sign-out and background).
 * [IMMEDIATE] writes on the caller's thread: tests stay deterministic.
 */
interface DiskWriter {
    /** Runs [task] now or later, after every task given before it. */
    fun write(task: () -> Unit)

    /** Waits for tasks submitted before this call to finish. */
    fun flush() {}

    companion object {
        /** On the caller's thread, at once. */
        val IMMEDIATE = object : DiskWriter {
            override fun write(task: () -> Unit) = task()
        }

        /** One background thread, first in first out (the app's). */
        fun serial(): DiskWriter {
            val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "link-disk").apply { isDaemon = true } }
            return object : DiskWriter {
                override fun write(task: () -> Unit) {
                    executor.execute {
                        try {
                            task()
                        } catch (e: Exception) {
                            // A full disk, a missing folder: the cache is only a copy. Never logs its contents.
                            Log.w("LinkStore", "cache not written: ${e.javaClass.simpleName}")
                        }
                    }
                }

                override fun flush() {
                    runCatching { executor.submit {}.get(2, TimeUnit.SECONDS) }
                }
            }
        }
    }
}
