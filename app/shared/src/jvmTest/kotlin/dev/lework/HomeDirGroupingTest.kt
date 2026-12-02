package dev.lework

import dev.lework.store.compactProjectDisplayPath
import dev.lework.store.isGenericOrHomeProjectPath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HomeDirGroupingTest {
    @Test
    fun mountedHomeDirsAreTreatedAsHomeFallback() {
        assertTrue(isGenericOrHomeProjectPath("/home/huxingqiu.99"))
        assertTrue(isGenericOrHomeProjectPath("/data00/home/huxingqiu.99"))
        assertTrue(isGenericOrHomeProjectPath("/data00/home/huxingqiu.99/work"))
        assertFalse(isGenericOrHomeProjectPath("/data00/home/huxingqiu.99/work/gecko"))
        assertFalse(isGenericOrHomeProjectPath("/Users/a/personal/lework"))
        assertEquals("~/work/gecko", compactProjectDisplayPath("/data00/home/huxingqiu.99/work/gecko"))
    }
}
