package ai.pipilot.feature.deployments

import ai.pipilot.core.ui.Loadable
import ai.pipilot.domain.model.Approval
import ai.pipilot.domain.model.Project
import ai.pipilot.domain.repository.ApiException
import ai.pipilot.testing.FakeRepositories
import ai.pipilot.testing.MainDispatcherRule
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ProjectInputTest {
    @Test fun acceptsOwnerNameAndPastedUrls() {
        assertEquals("octo/site", parseRepoInput("octo/site"))
        assertEquals("octo/site", parseRepoInput("  https://github.com/octo/site  "))
        assertEquals("octo/site", parseRepoInput("https://github.com/octo/site.git"))
        assertEquals("octo/site", parseRepoInput("github.com/octo/site/tree/main/docs"))
        assertTrue(isRepoName(parseRepoInput("https://www.github.com/octo/my.repo_1/")))
    }

    @Test fun rejectsAnythingElse() {
        listOf("", "octo", "octo/", "/site", "octo/site/extra", "a b/c", "../etc/passwd", "https://evil.example/octo/site").forEach {
            assertFalse("'$it' must be rejected", isRepoName(parseRepoInput(it)))
        }
    }

    /** The exact JSON the agent's GET /projects returns (see agent/tests/projects.test.js). */
    @Test fun decodesTheAgentsProjectView() {
        val json = Json { ignoreUnknownKeys = true; explicitNulls = false; coerceInputValues = true }
        val p = json.decodeFromString<Project>(
            """{"id":"p1","repo":"octo/site","ref":"main","sha":"${"a".repeat(40)}","kind":"static","state":"RUNNING","port":41233,"wantTunnel":true,"error":null,
            "createdAt":1,"updatedAt":2,"startedAt":3,"plan":{"run":"Built-in static file server","install":"none","ignoredLifecycleScripts":[]},
            "tunnel":{"id":"t1","projectId":"p1","url":"https://quiet-river-demo.trycloudflare.com","status":"active","error":null,"startedAt":4,"stoppedAt":null},"lastTunnel":null,"somethingNew":1}""",
        )
        assertTrue(p.isRunning); assertEquals("aaaaaaa", p.shortSha); assertTrue(p.tunnel!!.isLive)
    }
}

class ProjectsViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    @Test fun planningNeverStartsAnythingAndShowsTheApproval() = runTest {
        val r = FakeRepositories()
        val vm = ProjectsViewModel(r)
        vm.plan("https://github.com/octo/site", "", true)
        assertTrue(r.calls.contains("project:plan:octo/site::true"))
        assertTrue(r.calls.none { it.startsWith("project:start") || it.startsWith("tunnel:open") })
        val p = (vm.projects.value as Loadable.Ready).data.single()
        assertTrue(p.needsApproval)
        assertNull("no approval object yet, so the card says it expired rather than offering a fake button", vm.pending.value.forProject(p))
    }

    @Test fun forProjectMatchesOnlyPendingProjectDeployApprovals() {
        val p = Project("p1", "octo/site", "main", "a".repeat(40), "static", "PLANNED")
        fun ap(subject: String, target: String?, status: String = "pending") = Approval(id = "x", subject = subject, targetId = target, planHash = "h", status = status, requestedAt = 0, expiresAt = 1)
        assertNotNull(listOf(ap("project.deploy", "p1")).forProject(p))
        assertNull(listOf(ap("deployment.execute", "p1")).forProject(p))
        assertNull(listOf(ap("project.deploy", "other")).forProject(p))
        assertNull(listOf(ap("project.deploy", "p1", "consumed")).forProject(p))
    }

    @Test fun badRepoIsRejectedBeforeAnyNetworkCall() = runTest {
        val r = FakeRepositories()
        val vm = ProjectsViewModel(r)
        vm.plan("not a repo", "", true)
        assertTrue(r.calls.none { it.startsWith("project:plan") })
        assertTrue(vm.message.value!!.contains("owner/name"))
    }

    @Test fun planFailuresAreShownNotSwallowed() = runTest {
        val r = FakeRepositories().apply { planFailWith = ApiException(400, "BAD_REQUEST", "Could not tell how to run this repository.") }
        val vm = ProjectsViewModel(r)
        vm.plan("octo/empty", "", false)
        assertEquals("Could not tell how to run this repository.", vm.message.value)
        assertFalse("plan" in vm.busy.value)
    }

    @Test fun connectingGithubLoadsRepositoriesAndBlankTokenIsRefused() = runTest {
        val r = FakeRepositories()
        val vm = ProjectsViewModel(r)
        vm.connect("  ")
        assertTrue(r.calls.none { it == "github:connect" })
        vm.connect("ghp_example_token_value_123")
        assertTrue(vm.github.value!!.connected)
        assertTrue(r.calls.contains("github:repos"))
    }

    @Test fun tunnelLifecycle() = runTest {
        val r = FakeRepositories()
        val vm = ProjectsViewModel(r)
        vm.plan("octo/site", "", true)
        val p = (vm.projects.value as Loadable.Ready).data.single()
        vm.start(p)
        val running = (vm.projects.value as Loadable.Ready).data.single()
        assertTrue(running.isRunning)
        vm.openTunnel(running)
        val withLink = (vm.projects.value as Loadable.Ready).data.single()
        assertEquals("https://quiet-river-demo.trycloudflare.com", withLink.tunnel!!.url)
        vm.stopTunnel(withLink)
        assertNull((vm.projects.value as Loadable.Ready).data.single().tunnel)
        vm.remove(withLink)
        assertTrue((vm.projects.value as Loadable.Ready).data.isEmpty())
    }
}
