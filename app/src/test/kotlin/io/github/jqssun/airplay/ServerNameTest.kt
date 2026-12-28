package io.github.jqssun.airplay

import org.junit.Assert.assertEquals
import org.junit.Test

class ServerNameTest {

    @Test
    fun `a name typed in Settings wins over the box's own names`() {
        assertEquals("Phòng khách", ServerName.choose("Phòng khách", "MXQ Pro", "rk322x"))
    }

    @Test
    fun `without a typed name the box's device name is used`() {
        assertEquals("X96Air_P2", ServerName.choose(null, "X96Air_P2", "franklin"))
    }

    @Test
    fun `a typed name of only spaces counts as none`() {
        assertEquals("MXQ Pro", ServerName.choose("   ", "MXQ Pro", "rk322x"))
    }

    @Test
    fun `the model is used when the box has no device name`() {
        assertEquals("MXQpro", ServerName.choose("", null, "MXQpro"))
    }

    @Test
    fun `with nothing usable the old fixed name is kept`() {
        assertEquals("Android AirPlay", ServerName.choose(null, "", null))
    }

    @Test
    fun `spaces around and line breaks inside a name are tidied`() {
        assertEquals("MXQ Pro 4K", ServerName.choose(null, "  MXQ\nPro \t 4K ", null))
    }

    @Test
    fun `a long name is cut to what fits a DNS label next to the device id`() {
        val name = ServerName.choose("a".repeat(80))

        assertEquals("a".repeat(50), name)
    }

    @Test
    fun `the cut never splits a character`() {
        // "ộ" is 3 bytes in UTF-8 and "😀" is 4 (two chars in a Kotlin String).
        assertEquals("ộ".repeat(16), ServerName.choose("ộ".repeat(40)))
        assertEquals("😀".repeat(12), ServerName.choose("😀".repeat(20)))
    }

    @Test
    fun `a cut that ends on a space leaves no trailing space`() {
        assertEquals("a".repeat(49), ServerName.choose("a".repeat(49) + " tail"))
    }
}
