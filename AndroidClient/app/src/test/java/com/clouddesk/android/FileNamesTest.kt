package com.clouddesk.android

import com.clouddesk.android.files.FileNames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FileNamesTest {

    @Test
    fun existsRetryNaming() {
        assertEquals("photo.jpg", FileNames.attemptName("photo.jpg", 1))
        assertEquals("photo (2).jpg", FileNames.attemptName("photo.jpg", 2))
        assertEquals("photo (3).jpg", FileNames.attemptName("photo.jpg", 3))
        assertEquals("archive.tar (2).gz", FileNames.attemptName("archive.tar.gz", 2))
        assertEquals("README (2)", FileNames.attemptName("README", 2))
        assertEquals(".hidden (2)", FileNames.attemptName(".hidden", 2))
    }

    @Test
    fun firstAvailableSkipsTakenCaseInsensitively() {
        assertEquals(
            "photo (3).jpg",
            FileNames.firstAvailable("photo.jpg", listOf("PHOTO.JPG", "photo (2).jpg")),
        )
        assertEquals("new.txt", FileNames.firstAvailable("new.txt", listOf("other.txt")))
    }

    @Test
    fun mediaClassification() {
        assertTrue(FileNames.isImage("IMG_001.JPG"))
        assertTrue(FileNames.isImage("shot.png"))
        assertFalse(FileNames.isImage("clip.mp4"))
        assertTrue(FileNames.isVideo("clip.MP4"))
        assertTrue(FileNames.isVideo("movie.mkv"))
        assertFalse(FileNames.isVideo("notes.txt"))
        assertEquals("", FileNames.extensionOf("noext"))
        assertEquals("gz", FileNames.extensionOf("a.tar.gz"))
    }
}
