package tech.xvanturing.freeproxy.ui

import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.xvanturing.freeproxy.data.model.ProxyProfile
import tech.xvanturing.freeproxy.vpn.proxy.ProxyTestResult

class ProfileTestsTest {

    private fun profile(id: String) = ProxyProfile(id = id, name = id, host = "127.0.0.1")

    @Test
    fun `按延迟排序且不可用的排最后`() {
        val profiles = listOf("failed", "slow", "untested", "fast").map(::profile)
        val tests = ProfileTests()
            .finished(profiles[0], ProxyTestResult.Failure("x"))
            .finished(profiles[1], ProxyTestResult.Success(900))
            .finished(profiles[3], ProxyTestResult.Success(20))
        assertEquals(
            listOf("fast", "slow", "untested", "failed"),
            tests.sortByLatency(profiles).map { it.id },
        )
    }

    @Test
    fun `配置修改后旧结果失效`() {
        val original = profile("a")
        val tests = ProfileTests().finished(original, ProxyTestResult.Success(20))
        assertEquals(ProxyTestResult.Success(20), tests.resultOf(original))
        assertNull(tests.resultOf(original.copy(port = 1081)))
    }

    @Test
    fun `停止后可以立即重新开始`() = runBlocking {
        // 端口不合法的配置不需要网络就能得出结果
        val profiles = List(3) { profile("$it").copy(port = 0) }
        val runner = ProfileTestRunner(this)

        runner.testAll(profiles)
        assertEquals(ProfileTests.BatchProgress(0, 3), runner.state.value.batch)
        runner.cancelAll()
        assertNull(runner.state.value.batch)
        assertTrue(runner.state.value.pending.isEmpty())

        runner.testAll(profiles)
        val finished = runner.state.first { it.batch == null }
        assertTrue(finished.pending.isEmpty())
        assertTrue(profiles.all { finished.resultOf(it) is ProxyTestResult.Failure })
        coroutineContext.cancelChildren()
    }
}
