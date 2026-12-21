package dev.lework

import dev.lework.store.compactProjectDisplayPath
import dev.lework.store.isHomeOrRootProjectPath
import dev.lework.store.projectDirectoryShortLabel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HomeDirGroupingTest {
    @Test
    fun mountedHomeDirsAreTreatedAsHomeRootWhileSubdirsStayExact() {
        assertTrue(isHomeOrRootProjectPath("/home/huxingqiu.99"))
        assertTrue(isHomeOrRootProjectPath("/data00/home/huxingqiu.99"))
        assertTrue(isHomeOrRootProjectPath("/Users/a"))
        assertTrue(isHomeOrRootProjectPath("/root"))
        assertTrue(isHomeOrRootProjectPath("~"))
        assertTrue(isHomeOrRootProjectPath("/"))
        // Top-level directories under home split cleanly into their own launch-dir groups
        assertFalse(isHomeOrRootProjectPath("/data00/home/huxingqiu.99/work"))
        assertFalse(isHomeOrRootProjectPath("/data00/home/huxingqiu.99/work/gecko"))
        assertFalse(isHomeOrRootProjectPath("/Users/a/personal"))
        assertFalse(isHomeOrRootProjectPath("/Users/a/personal/lework"))
        assertFalse(isHomeOrRootProjectPath("/Users/a/Desktop"))
        assertFalse(isHomeOrRootProjectPath("/Users/a/my-projects"))
        assertEquals("~/work/gecko", compactProjectDisplayPath("/data00/home/huxingqiu.99/work/gecko"))
        assertEquals("~", compactProjectDisplayPath("/data00/home/huxingqiu.99"))
        assertEquals("~", projectDirectoryShortLabel("/data00/home/huxingqiu.99"))
        assertEquals("work", projectDirectoryShortLabel("/data00/home/huxingqiu.99/work"))
    }
}
