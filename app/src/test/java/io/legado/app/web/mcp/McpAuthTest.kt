package io.legado.app.web.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MCP 接口鉴权纯逻辑测试：令牌提取的三种来源、优先级与放行判定。
 */
class McpAuthTest {

    private val expected = "secret-token-123"

    @Test
    fun `extract from Authorization Bearer header`() {
        val token = McpAuth.extractToken(null, "Bearer secret-token-123", null)
        assertEquals(expected, token)
    }

    @Test
    fun `extract from Authorization header is case insensitive on scheme`() {
        val token = McpAuth.extractToken(null, "bearer secret-token-123", null)
        assertEquals(expected, token)
    }

    @Test
    fun `extract from token header`() {
        val token = McpAuth.extractToken(null, null, "secret-token-123")
        assertEquals(expected, token)
    }

    @Test
    fun `extract from query token parameter`() {
        val token = McpAuth.extractToken("a=1&token=secret-token-123", null, null)
        assertEquals(expected, token)
    }

    @Test
    fun `extract from query k parameter`() {
        val token = McpAuth.extractToken("k=secret-token-123", null, null)
        assertEquals(expected, token)
    }

    @Test
    fun `query takes priority over headers`() {
        val token = McpAuth.extractToken(
            "k=query-token",
            "Bearer header-token",
            "header-token",
        )
        assertEquals("query-token", token)
    }

    @Test
    fun `Bearer wins over token header when no query`() {
        val token = McpAuth.extractToken(null, "Bearer bearer-token", "header-token")
        assertEquals("bearer-token", token)
    }

    @Test
    fun `missing token returns null`() {
        assertNull(McpAuth.extractToken(null, null, null))
    }

    @Test
    fun `blank query is ignored`() {
        assertNull(McpAuth.extractToken("  ", null, null))
    }

    @Test
    fun `query pair without equals sign is tolerated`() {
        assertNull(McpAuth.extractToken("token", null, null))
        assertEquals("v", McpAuth.extractToken("token=v&orphan", null, null))
    }

    @Test
    fun `query pair with empty value does not match`() {
        assertNull(McpAuth.extractToken("token=", null, null))
    }

    @Test
    fun `non-Bearer authorization header is ignored`() {
        assertNull(McpAuth.extractToken(null, "Basic dXNlcjpwYXNz", null))
    }

    @Test
    fun `matching token is authorized`() {
        assertTrue(McpAuth.isAuthorized(expected, "secret-token-123"))
    }

    @Test
    fun `mismatched token is rejected`() {
        assertFalse(McpAuth.isAuthorized(expected, "wrong-token"))
    }

    @Test
    fun `null token is rejected`() {
        assertFalse(McpAuth.isAuthorized(expected, null))
    }

    @Test
    fun `empty token is rejected`() {
        assertFalse(McpAuth.isAuthorized(expected, ""))
    }
}
