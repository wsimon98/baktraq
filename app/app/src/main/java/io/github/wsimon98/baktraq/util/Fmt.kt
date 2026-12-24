package io.github.wsimon98.baktraq.util

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Fmt {
    fun dur(ms: Long): String {
        val s = ms / 1000
        val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }
    fun title(epoch: Long): String = SimpleDateFormat("EEE MMM d · h:mm a", Locale.US).format(Date(epoch))
    fun clock(epoch: Long): String = SimpleDateFormat("h:mm:ss", Locale.US).format(Date(epoch))
}
