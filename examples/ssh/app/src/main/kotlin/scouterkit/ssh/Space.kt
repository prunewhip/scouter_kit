package scouterkit.ssh

import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min

// Room on the phone for a download. A full phone fails everywhere, in other apps too, and a model that stopped half way
// keeps it full: so nothing is started that would not leave some room.
object Space {
    private const val SPARE = 500_000_000L // left after a big one; after a small one twice its size

    // Why `need` more bytes do not go into `free`, or null where they do.
    fun lacking(need: Long, free: Long): String? {
        val short = need + min(SPARE, 2 * need) - free
        return if (need <= 0 || short <= 0) null
            else "the phone is too full: this needs ${size(need, true)}, ${size(free)} are free. Free up ${size(short, true)} and try again"
    }

    // up: what is needed, never a little less than it is; else what there is, never a little more.
    fun size(bytes: Long, up: Boolean = false): String {
        fun whole(x: Double) = if (up) ceil(x) else floor(x)
        return if (bytes >= 1_000_000_000) "%.1f GB".format(Locale.US, whole(bytes / 1e8) / 10) else "${whole(bytes / 1e6).toLong()} MB"
    }
}
