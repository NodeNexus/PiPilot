package ai.pipilot.feature.deployments

import ai.pipilot.core.ui.Loadable
import ai.pipilot.domain.model.Approval
import ai.pipilot.domain.model.Deployment
import ai.pipilot.domain.model.DeploymentTemplate
import ai.pipilot.testing.FakeRepositories
import ai.pipilot.testing.Fixtures
import ai.pipilot.testing.MainDispatcherRule
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SchemaFormTest {
    private val templates = Fixtures.load<List<DeploymentTemplate>>("deploy_templates")
    private val minecraft = templates.first { it.key == "minecraft-java" }
    private val fields = parseSchema(minecraft.params)
    private fun f(k: String) = fields.first { it.key == k }

    @Test fun parsesTheAgentsRealTemplateSchema() {
        assertEquals(listOf("name", "version", "acceptEula", "memoryMb", "port", "maxPlayers", "exposure", "backup"), fields.map { it.key })
        assertEquals("integer", f("memoryMb").type); assertEquals(1024.0, f("memoryMb").minimum); assertEquals(6144.0, f("memoryMb").maximum)
        assertEquals("enum", f("exposure").type); assertEquals(listOf("lan", "localhost"), f("exposure").options)
        assertTrue(f("acceptEula").mustBeTrue); assertTrue(f("version").required)
        assertEquals("2048", initialValues(fields)["memoryMb"]); assertEquals("false", initialValues(fields)["acceptEula"])
    }

    @Test fun validationMirrorsTheAgent() {
        assertEquals("Required", validateField(f("version"), ""))
        assertEquals("Minimum 1024", validateField(f("memoryMb"), "512"))
        assertEquals("Maximum 6144", validateField(f("memoryMb"), "9000"))
        assertEquals("Whole number required", validateField(f("memoryMb"), "1.5"))
        assertEquals("Must be accepted", validateField(f("acceptEula"), "false"))
        assertTrue(validateField(f("name"), "Bad Name")!!.startsWith("Lowercase"))
        assertNull(validateField(f("name"), "mc-1"))
        assertNull(validateField(f("memoryMb"), ""))  // optional with default
        val gitea = parseSchema(templates.first { it.key == "gitea" }.params)
        assertEquals("Exact version like 1.22.3", validateField(gitea.first { it.key == "version" }, "latest"))
        assertNull(validateField(gitea.first { it.key == "version" }, "1.22.3"))
    }

    @Test fun buildsTypedParamsAndOmitsEmptyOptionals() {
        val values = initialValues(fields) + mapOf("version" to "1.21.4", "acceptEula" to "true", "maxPlayers" to "")
        val p = buildParams(fields, values)
        assertEquals(JsonPrimitive(2048L), p["memoryMb"])
        assertEquals(JsonPrimitive(true), p["acceptEula"])
        assertEquals(JsonPrimitive("1.21.4"), p["version"])
        assertFalse(p.containsKey("maxPlayers"))
        val kuma = parseSchema(templates.first { it.key == "uptime-kuma" }.params)
        assertEquals(JsonPrimitive(0.5), buildParams(kuma, mapOf("cpus" to "0.5"))["cpus"])
    }
}

class DeploymentsViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    private fun repos() = FakeRepositories().apply { templatesValue = Fixtures.load("deploy_templates") }

    @Test fun invalidFormIsNotSubmitted() = runTest {
        val r = repos()
        val vm = DeploymentsViewModel(r)
        vm.startForm(r.templatesValue.first { it.key == "minecraft-java" })
        vm.submit()
        val f = vm.form.value!!
        assertEquals("Required", f.errors["version"]); assertEquals("Must be accepted", f.errors["acceptEula"])
        assertTrue(r.calls.none { it.startsWith("plan:") })
    }

    @Test fun validFormCreatesPlanAndOpensDetail() = runTest {
        val r = repos()
        val vm = DeploymentsViewModel(r)
        vm.startForm(r.templatesValue.first { it.key == "minecraft-java" })
        vm.setEngine("native")
        vm.setValue("version", "1.21.4"); vm.setValue("acceptEula", "true"); vm.setValue("memoryMb", "3072")
        vm.checkVersion()
        assertTrue(r.calls.contains("version:minecraft-java:1.21.4"))
        assertTrue(vm.form.value!!.versionCheck!!.exists)
        vm.submit()
        val plan = r.calls.first { it.startsWith("plan:") }
        assertTrue(plan, plan.startsWith("plan:minecraft-java:native:"))
        assertTrue(plan, plan.contains("\"memoryMb\":3072") && plan.contains("\"acceptEula\":true"))
        assertNull(vm.form.value)
        assertEquals("dep-1", vm.selected.value)
        assertEquals("CREATED", (vm.detail.value as Loadable.Ready).data.deployment.state)
    }

    @Test fun progressEventsReloadTheOpenDeployment() = runTest {
        val r = repos()
        val dep = Fixtures.load<Deployment>("deployment")
        r.deploymentsValue += dep
        r.approvalsValue = Fixtures.load<List<Approval>>("approvals")
        val vm = DeploymentsViewModel(r)
        vm.open(dep.id)
        val d1 = (vm.detail.value as Loadable.Ready).data
        assertEquals("AWAITING_APPROVAL", d1.deployment.state)
        assertTrue("approval for this deployment is shown", d1.approvals.any { it.deploymentId == dep.id && it.isPending })
        r.deploymentsValue[0] = dep.copy(state = "EXECUTING")
        r.realtime.emit("deployments.progress", buildJsonObject { put("deploymentId", dep.id); put("to", "EXECUTING") })
        assertEquals("EXECUTING", (vm.detail.value as Loadable.Ready).data.deployment.state)
    }

    @Test fun rollbackAndCancelCallTheApi() = runTest {
        val r = repos()
        val dep = Fixtures.load<Deployment>("deployment").copy(state = "COMPLETED")
        r.deploymentsValue += dep
        r.approvalsValue = Fixtures.load("approvals")
        val vm = DeploymentsViewModel(r)
        vm.open(dep.id)
        vm.requestRollback(dep)
        vm.backupData(dep)
        assertTrue(r.calls.contains("rollback:${dep.id}"))
        assertTrue(r.calls.contains("backup:deployment-data:${dep.id}"))
        assertEquals("Data backup queued", vm.message.value)
    }
}
