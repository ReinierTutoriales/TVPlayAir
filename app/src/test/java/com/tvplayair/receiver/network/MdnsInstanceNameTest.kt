package com.tvplayair.receiver.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MdnsInstanceNameTest {
    @Test
    fun matchesTheRegisteredNameWithAndWithoutDnsEscapes() {
        assertTrue(MdnsAdvertiser.isSameInstance("TV Sala", "TV Sala"))
        assertTrue(MdnsAdvertiser.isSameInstance("TV\\032Sala\\032(2)", "TV Sala (2)"))
        assertTrue(MdnsAdvertiser.isSameInstance("021234567890@TV Sala", "021234567890@tv sala"))
    }

    @Test
    fun doesNotMatchAnotherReceiver() {
        assertFalse(MdnsAdvertiser.isSameInstance("TV Sala", "TV Sala (2)"))
        assertFalse(MdnsAdvertiser.isSameInstance(null, "TV Sala"))
    }
}
