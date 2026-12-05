package app.nextroom.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdatesTest {
    @Test fun findsTheApkInGitHubsReleaseJson() {
        val json = """{"tag_name":"v1.4.0","assets":[
            {"name":"Nextroom-1.4.0.zip","browser_download_url":"https://x/zip"},
            {"name":"Nextroom-1.4.0.apk","browser_download_url":"https://x/apk"}]}"""
        assertEquals(Updates.Release("1.4.0", "https://x/apk"), Updates.parse(json))
        assertNull(Updates.parse("""{"tag_name":"v1.3.2","assets":[{"name":"Nextroom-1.3.2.zip","browser_download_url":"u"}]}"""))
    }

    @Test fun comparesVersionsByNumber() {
        assertTrue(Updates.newer("1.10.0", "1.9.2"))
        assertTrue(Updates.newer("1.4", "1.3.9"))
        assertFalse(Updates.newer("1.4.0", "1.4"))
        assertFalse(Updates.newer("1.3.2", "1.4.0"))
    }
}
