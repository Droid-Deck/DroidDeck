package com.droiddeck.launcher.agent

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class HermesTest {
    private val session = "ses_1"
    private fun json(line: String) = JSONObject(line)
    private fun update(u: String) = """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"$session","update":$u}}"""

    /** Drives a new process through initialize and session/new to the prompt, returning it and the prompt's id. */
    private fun opened(options: AgentHarness.Options = AgentHarness.Options()): Pair<Hermes.Protocol, Int> {
        val p = Hermes.Protocol()
        var line = p.input("hi", null, options, started = true).single()
        while (true) {
            val request = json(line)
            if (request.getString("method") == "session/prompt") return p to request.getInt("id")
            line = p.parse("""{"jsonrpc":"2.0","id":${request.getInt("id")},"result":{"sessionId":"$session"}}""")!!.reply.single()
        }
    }

    @Test fun turnsRunHermesAcp() {
        assertEquals(listOf("/bin/sh", "-c", "mkdir -p /root/.cache/droiddeck; exec \"\$@\" 2>/root/.cache/droiddeck/hermes.log", "sh", "/root/.local/bin/hermes", "acp"),
            Hermes.turn("hi", null, AgentHarness.Options()))
        assertFalse(Hermes.plans)
        assertEquals(listOf("minimal", "low", "medium", "high", "xhigh", "max", "ultra"), Hermes.efforts)
    }

    @Test fun theWebappCommandOpensTheBrowserClientThroughAWindowTicket() {
        val command = requireNotNull(Hermes.webapp).joinToString(" ")
        assertTrue(command.contains("hermes webapp --no-open"))
        assertTrue(command.contains("api/webapp/window-ticket"))
        assertTrue(command.contains("--connect-timeout 2"))
        assertTrue(command.contains("--max-time 10"))
        assertTrue(command.contains("exec /root/.local/bin/android-open"))
    }

    @Test fun theSignInProbeRecognizesSingleAndDoubleQuotedCustomProviders() {
        assertTrue(Hermes.signedIn.last().contains("""['\"]?custom['\"]?"""))
    }

    @Test fun aNewProcessOpensItsSessionAndSetsModelEffortAndPermissionBeforeThePrompt() {
        val p = Hermes.Protocol()
        val init = json(p.input("hi", null,
            AgentHarness.Options(model = "openrouter:anthropic/claude-opus-4.6", effort = "high", permission = AgentHarness.EDITS, workdir = "/root/DroidDeck", brief = "brief"),
            started = true).single())
        assertEquals("initialize", init.getString("method"))
        val new = json(p.parse("""{"jsonrpc":"2.0","id":${init.getInt("id")},"result":{"protocolVersion":1}}""")!!.reply.single())
        assertEquals("session/new", new.getString("method"))
        assertEquals("/root/DroidDeck", new.getJSONObject("params").getString("cwd"))
        val created = p.parse("""{"jsonrpc":"2.0","id":${new.getInt("id")},"result":{"sessionId":"$session","configOptions":[]}}""")!!
        assertEquals(session, created.conversation)
        val sent = mutableListOf<JSONObject>()
        var line = created.reply.single()
        while (true) {
            val request = json(line)
            sent += request
            if (request.getString("method") == "session/prompt") break
            line = p.parse("""{"jsonrpc":"2.0","id":${request.getInt("id")},"result":{}}""")!!.reply.single()
        }
        assertEquals(listOf("model" to "openrouter:anthropic/claude-opus-4.6", "reasoning_effort" to "high", "edit_approval_policy" to "workspace_session"),
            sent.dropLast(1).map { it.getJSONObject("params").let { o -> o.getString("configId") to o.getString("value") } })
        assertEquals("brief\n\nhi", sent.last().getJSONObject("params").getJSONArray("prompt").getJSONObject(0).getString("text"))
        val again = json(p.input("two", session, AgentHarness.Options(brief = "brief"), started = false).single())
        assertEquals("session/prompt", again.getString("method"))
        assertEquals("two", again.getJSONObject("params").getJSONArray("prompt").getJSONObject(0).getString("text"))
    }

    @Test fun permissionAnswersUseHermesOptionIds() {
        val (p, _) = opened()
        p.parse(update("""{"sessionUpdate":"tool_call","toolCallId":"c1","title":"bash","kind":"execute","status":"pending","rawInput":{}}"""))
        val ask = p.parse("""{"jsonrpc":"2.0","id":0,"method":"session/request_permission","params":{"sessionId":"$session","toolCall":{"toolCallId":"c1","title":"touch /w/x","kind":"execute","status":"pending","rawInput":{"command":"touch /w/x"}},"options":[{"optionId":"allow_once","kind":"allow_once","name":"Allow once"},{"optionId":"deny","kind":"reject_once","name":"Deny"}]}}""")!!.approval!!
        assertEquals("Bash", ask.tool)
        assertEquals("touch /w/x", ask.input)
        assertEquals("allow_once", json(p.answer(ask, allow = true)).getJSONObject("result").getJSONObject("outcome").getString("optionId"))
        assertEquals("deny", json(p.answer(ask, allow = false)).getJSONObject("result").getJSONObject("outcome").getString("optionId"))
    }

    @Test fun aRefusedModelEndsTheTurnButARefusedEffortDoesNot() {
        val p = Hermes.Protocol()
        val init = json(p.input("hi", null, AgentHarness.Options(model = "x:y", effort = "high"), started = true).single())
        val new = json(p.parse("""{"jsonrpc":"2.0","id":${init.getInt("id")},"result":{}}""")!!.reply.single())
        val created = p.parse("""{"jsonrpc":"2.0","id":${new.getInt("id")},"result":{"sessionId":"$session"}}""")!!
        val model = json(created.reply.single())
        assertEquals("model", model.getJSONObject("params").getString("configId"))
        assertEquals(listOf(AgentHost.Entry.Finished("No such model")),
            p.parse("""{"jsonrpc":"2.0","id":${model.getInt("id")},"error":{"code":-32602,"message":"No such model"}}""")!!.entries)

        val q = Hermes.Protocol()
        val qInit = json(q.input("hi", null, AgentHarness.Options(effort = "high"), started = true).single())
        val qNew = json(q.parse("""{"jsonrpc":"2.0","id":${qInit.getInt("id")},"result":{}}""")!!.reply.single())
        val qCreated = q.parse("""{"jsonrpc":"2.0","id":${qNew.getInt("id")},"result":{"sessionId":"$session"}}""")!!
        val effort = json(qCreated.reply.single())
        assertEquals("reasoning_effort", effort.getJSONObject("params").getString("configId"))
        var line = q.parse("""{"jsonrpc":"2.0","id":${effort.getInt("id")},"error":{"code":-32602,"message":"no"}}""")!!.reply.single()
        while (json(line).getString("method") != "session/prompt") {
            val config = json(line)
            line = q.parse("""{"jsonrpc":"2.0","id":${config.getInt("id")},"result":{}}""")!!.reply.single()
        }
        assertEquals("session/prompt", json(line).getString("method"))
    }

    @Test fun aKeySetsTheProviderAndDefaultAndKeepsOtherConfig() {
        val root = Files.createTempDirectory("rootfs").toFile()
        val config = File(root, "root/.hermes/config.yaml").apply { parentFile!!.mkdirs() }
        config.writeText("""
            model:
              default: "anthropic/claude-opus-4.6"
              provider: "auto"
              base_url: "https://openrouter.ai/api/v1"
            database:
              journal_mode: "wal"
        """.trimIndent())
        Hermes.saveKey(root, provider("openrouter"), " sk-or-1 \n")
        assertTrue(File(root, "root/.hermes/.env").readText().contains("OPENROUTER_API_KEY=sk-or-1\n"))
        assertEquals("openrouter", Hermes.configValue(config, "provider"))
        assertEquals("anthropic/claude-opus-4.6", Hermes.configValue(config, "default"))
        assertEquals(null, Hermes.configValue(config, "base_url"))
        assertTrue(config.readText().contains("journal_mode"))
        assertEquals(setOf("openrouter"), Hermes.keys(root))
        assertTrue(Hermes.models(root).any { it.id == "openrouter:anthropic/claude-opus-4.6" })

        Hermes.saveKey(root, provider("anthropic"), "sk-ant")
        assertEquals("anthropic", Hermes.configValue(config, "provider"))
        assertEquals("claude-opus-4-6", Hermes.configValue(config, "default"))
        assertEquals(setOf("openrouter", "anthropic"), Hermes.keys(root))
        assertTrue(Hermes.models(root).any { it.id.startsWith("anthropic:") })
        assertTrue(Hermes.models(root).any { it.id.startsWith("openrouter:") })

        Hermes.removeKey(root, provider("openrouter"))
        assertEquals(setOf("anthropic"), Hermes.keys(root))
        assertFalse(File(root, "root/.hermes/.env").readText().contains("OPENROUTER_API_KEY=sk-or-1"))
    }

    @Test fun openAiKeepsItsSelectedModelEvenWhenItIsNotCurated() {
        val root = Files.createTempDirectory("rootfs").toFile()
        File(root, "root/.hermes").mkdirs()
        File(root, "root/.hermes/.env").writeText("OPENAI_API_KEY=sk-openai\n")
        File(root, "root/.hermes/config.yaml").writeText("""
            model:
              default: "gpt-5.5"
              provider: "openai-api"
        """.trimIndent())
        assertEquals(setOf("openai"), Hermes.keys(root))
        assertTrue(Hermes.models(root).any { it.id == "openai-api:gpt-5.5" })
    }

    @Test fun anInlineModelCommentStillUpdatesTheSameMapping() {
        val root = Files.createTempDirectory("rootfs").toFile()
        val config = File(root, "root/.hermes/config.yaml").apply { parentFile!!.mkdirs() }
        config.writeText("""
            model:  # managed by hand
              default: "old"
            # this comment stays inside the mapping
              provider: "auto"

            # next section
            database:
              journal_mode: "wal"
        """.trimIndent())
        Hermes.saveKey(root, provider("openrouter"), "sk-or-1")
        assertEquals("openrouter", Hermes.configValue(config, "provider"))
        assertEquals("anthropic/claude-opus-4.6", Hermes.configValue(config, "default"))
        val text = config.readText()
        assertEquals(1, text.lines().count { it.startsWith("model:") })
        assertTrue(text.contains("# this comment stays inside the mapping"))
        assertTrue(text.contains("# next section"))
        assertTrue(text.contains("journal_mode"))
    }

    @Test fun dontAskUsesHermesSessionPolicy() {
        val p = Hermes.Protocol()
        val init = json(p.input("hi", null, AgentHarness.Options(permission = AgentHarness.DONT_ASK), started = true).single())
        val new = json(p.parse("""{"jsonrpc":"2.0","id":${init.getInt("id")},"result":{"protocolVersion":1}}""")!!.reply.single())
        val created = p.parse("""{"jsonrpc":"2.0","id":${new.getInt("id")},"result":{"sessionId":"$session","configOptions":[]}}""")!!
        val values = mutableListOf<Pair<String, String>>()
        var line = created.reply.single()
        while (true) {
            val request = json(line)
            if (request.getString("method") == "session/prompt") break
            values += request.getJSONObject("params").let { o -> o.getString("configId") to o.getString("value") }
            line = p.parse("""{"jsonrpc":"2.0","id":${request.getInt("id")},"result":{}}""")!!.reply.single()
        }
        assertTrue(values.contains("edit_approval_policy" to "session"))
    }

    @Test fun aFailedEnvWriteRestoresTheConfig() {
        val root = Files.createTempDirectory("rootfs").toFile()
        val hermes = File(root, "root/.hermes").apply { mkdirs() }
        val config = File(hermes, "config.yaml")
        val original = """
            model:
              default: "old"
              provider: "auto"
        """.trimIndent()
        config.writeText(original)
        File(hermes, ".env").mkdirs()
        val error = runCatching { Hermes.saveKey(root, provider("openrouter"), "sk-or-1") }.exceptionOrNull()
        assertTrue(error != null)
        assertEquals(original, config.readText())
    }

    @Test fun singleQuotedScalarsAreDecoded() {
        val root = Files.createTempDirectory("rootfs").toFile()
        val config = File(root, "root/.hermes/config.yaml").apply { parentFile!!.mkdirs() }
        config.writeText("""
            model:
              default: 'it''s'
              provider: 'openai-api'
        """.trimIndent())
        assertEquals("it's", Hermes.configValue(config, "default"))
        assertEquals("openai-api", Hermes.configValue(config, "provider"))
    }

    @Test fun configKeepsTheModelMappingsIndentation() {
        val root = Files.createTempDirectory("rootfs").toFile()
        val config = File(root, "root/.hermes/config.yaml").apply { parentFile!!.mkdirs() }
        config.writeText("""
            model:
                default: "old"
                provider: "auto"
        """.trimIndent())
        Hermes.saveKey(root, provider("custom"), "sk", "host:1234") { _, _ -> """{"data":[{"id":"m"}]}""" }
        val lines = config.readLines()
        assertTrue(lines.any { it.startsWith("    provider: ") })
        assertTrue(lines.any { it.startsWith("    default: ") })
        assertTrue(lines.any { it.startsWith("    base_url: ") })
        assertTrue(lines.any { it.startsWith("    api_key: ") })
        assertTrue(lines.none { it.startsWith("  provider: ") || it.startsWith("  default: ") || it.startsWith("  base_url: ") || it.startsWith("  api_key: ") })
    }

    @Test fun aCustomServerIsSavedInConfigWithTheModelsItLists() {
        val root = Files.createTempDirectory("rootfs").toFile()
        val asked = mutableListOf<Pair<String, String?>>()
        Hermes.saveKey(root, provider("custom"), " sk-lan ", "192.168.1.20:11434/") { url, key ->
            asked += url to key
            """{"object":"list","data":[{"id":"qwen3:8b"},{"id":"gpt-oss:20b"},{"id":"qwen3:8b"}]}"""
        }
        assertEquals(listOf("http://192.168.1.20:11434/v1/models" to "sk-lan"), asked)
        val config = File(root, "root/.hermes/config.yaml")
        assertEquals("custom", Hermes.configValue(config, "provider"))
        assertEquals("qwen3:8b", Hermes.configValue(config, "default"))
        assertEquals("http://192.168.1.20:11434/v1", Hermes.configValue(config, "base_url"))
        assertEquals("sk-lan", Hermes.configValue(config, "api_key"))
        assertEquals(setOf("custom"), Hermes.keys(root))
        assertEquals(listOf(AgentHarness.Model("custom:qwen3:8b", "qwen3:8b")), Hermes.models(root))

        Hermes.removeKey(root, provider("custom"))
        assertEquals("auto", Hermes.configValue(config, "provider"))
        assertEquals(null, Hermes.configValue(config, "base_url"))
        assertEquals(emptySet<String>(), Hermes.keys(root))
    }

    @Test fun aCustomServerWithoutAKeyIsSavedAndOffered() {
        val root = Files.createTempDirectory("rootfs").toFile()
        Hermes.saveKey(root, provider("custom"), "", "10.0.0.9:8000/v1") { url, key ->
            assertEquals("http://10.0.0.9:8000/v1/models", url)
            assertNull(key)
            """{"data":[{"id":"local-model"}]}"""
        }
        val config = File(root, "root/.hermes/config.yaml")
        assertEquals("custom", Hermes.configValue(config, "provider"))
        assertEquals("local-model", Hermes.configValue(config, "default"))
        assertNull(Hermes.configValue(config, "api_key"))
        assertEquals(setOf("custom"), Hermes.keys(root))
        assertEquals(listOf(AgentHarness.Model("custom:local-model", "local-model")), Hermes.models(root))
    }

    @Test fun aServerWithoutModelsIsNotSaved() {
        val root = Files.createTempDirectory("rootfs").toFile()
        val error = runCatching { Hermes.saveKey(root, provider("custom"), "", "localhost:1234") { _, _ -> """{"data":[]}""" } }.exceptionOrNull()
        assertEquals("No models at http://localhost:1234/v1", error?.message)
        assertFalse(File(root, "root/.hermes/config.yaml").exists())
    }

    @Test fun modelIdsSkipWhatTheUserlandPrintsFirst() {
        assertEquals(listOf("m"), Hermes.modelIds("proot warning\n{\"data\":[{\"id\":\"m\"}]}\n"))
        assertEquals(emptyList<String>(), Hermes.modelIds("curl: (7) Failed to connect"))
        assertEquals("http://a/v1", Hermes.endpoint("a"))
        assertEquals("https://a/api/v1", Hermes.endpoint("https://a/api/v1/"))
    }

    private fun provider(id: String) = Hermes.providers.first { it.id == id }
}
