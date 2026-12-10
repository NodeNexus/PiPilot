package ai.pipilot.feature.network

import org.junit.Assert.assertEquals
import org.junit.Test

class NetworkTest {
    @Test fun exposureClassification() {
        assertEquals("loopback", exposure("127.0.0.1")); assertEquals("loopback", exposure("::1"))
        assertEquals("all interfaces", exposure("0.0.0.0")); assertEquals("all interfaces", exposure("::"))
        assertEquals("tailscale", exposure("100.101.102.103")); assertEquals("specific", exposure("192.168.1.20"))
    }
}
