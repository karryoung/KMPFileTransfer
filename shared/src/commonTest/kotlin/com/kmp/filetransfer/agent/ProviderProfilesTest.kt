package com.kmp.filetransfer.agent

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ProviderProfilesTest {

    private fun profile(
        id: String,
        model: String = "qwen-plus",
        baseUrl: String = "https://dashscope.aliyuncs.com/compatible-mode/v1",
        apiKey: String = "sk-$id",
    ) = ProviderProfile(id = id, baseUrl = baseUrl, model = model, apiKey = apiKey)

    @Test
    fun displayNames_useModelContent_andIncrementDuplicates() {
        val names = profileDisplayNames(
            listOf(
                profile("a", model = "qwen-plus"),
                profile("b", model = "qwen-plus"),
                profile("c", model = "qwen-plus"),
                profile("d", model = "deepseek-chat"),
            )
        )
        assertEquals("qwen-plus", names["a"])
        assertEquals("qwen-plus (2)", names["b"])
        assertEquals("qwen-plus (3)", names["c"])
        assertEquals("deepseek-chat", names["d"])
    }

    @Test
    fun displayNames_fallsBackToBaseUrlWhenModelBlank() {
        val names = profileDisplayNames(listOf(profile("a", model = "  ")))
        assertTrue(names["a"]!!.startsWith("https://"))
    }

    @Test
    fun maskApiKey_keepsLastFourOnly() {
        assertEquals("••••1234", maskApiKey("sk-abcdef-1234"))
        assertEquals("••••", maskApiKey("1234"))
        assertEquals("••••", maskApiKey("  "))
    }

    @Test
    fun groupKey_normalizesTrailingSlashAndWhitespace() {
        assertEquals(
            profileGroupKey("https://a.test/v1/", " m "),
            profileGroupKey(" https://a.test/v1", "m"),
        )
        assertNotEquals(
            profileGroupKey("https://a.test/v1", "m"),
            profileGroupKey("https://a.test/v1", "m2"),
        )
        assertNotEquals(
            profileGroupKey("https://a.test/v1", "m"),
            profileGroupKey("https://b.test/v1", "m"),
        )
    }

    @Test
    fun upsert_sameGroupSameKey_updatesExistingWithoutDuplicating() {
        val first = upsertProfile(
            existing = emptyList(),
            baseUrl = "https://a.test/v1",
            model = "m",
            apiKey = "key-1",
            validated = true,
            now = 100,
            newId = "p1",
        )
        assertEquals(1, first.size)
        assertEquals(100, first[0].lastValidatedAt)

        val second = upsertProfile(
            existing = first,
            baseUrl = "https://a.test/v1/",
            model = "m",
            apiKey = "key-1",
            validated = true,
            now = 200,
            newId = "p2",
        )
        assertEquals(1, second.size)
        assertEquals("p1", second[0].id)
        assertEquals(200, second[0].lastValidatedAt) // 再次验证通过刷新验证时间
        assertEquals(200, second[0].lastUsedAt)

        val forced = upsertProfile(
            existing = second,
            baseUrl = "https://a.test/v1",
            model = "m",
            apiKey = "key-1",
            validated = false,
            now = 300,
            newId = "p3",
        )
        assertEquals(1, forced.size)
        assertEquals(200, forced[0].lastValidatedAt) // 无验证保存保留旧的验证时间
        assertEquals(300, forced[0].lastUsedAt)
    }

    @Test
    fun upsert_sameGroupDifferentKey_keepsMultipleProfiles() {
        val list1 = upsertProfile(emptyList(), "https://a.test/v1", "m", "key-1", true, 100, "p1")
        val list2 = upsertProfile(list1, "https://a.test/v1", "m", "key-2", true, 200, "p2")
        assertEquals(2, list2.size)
        // 最近使用在前
        assertEquals("key-2", list2[0].apiKey)
        assertEquals("key-1", list2[1].apiKey)
    }

    @Test
    fun upsert_differentModelOrBase_keepsSeparateProfiles() {
        val list1 = upsertProfile(emptyList(), "https://a.test/v1", "m1", "key", true, 100, "p1")
        val list2 = upsertProfile(list1, "https://a.test/v1", "m2", "key", true, 200, "p2")
        val list3 = upsertProfile(list2, "https://b.test/v1", "m1", "key", true, 300, "p3")
        assertEquals(3, list3.size)
    }

    @Test
    fun upsert_invalidNewProfile_hasZeroValidatedAt() {
        val list = upsertProfile(emptyList(), "https://a.test/v1", "m", "key", false, 100, "p1")
        assertEquals(0L, list[0].lastValidatedAt)
        assertEquals(100L, list[0].lastUsedAt)
    }

    @Test
    fun upsert_capsAtMaxProfiles_evictingLeastRecentlyUsed() {
        var list = emptyList<ProviderProfile>()
        repeat(25) { i ->
            list = upsertProfile(
                existing = list,
                baseUrl = "https://a.test/v1",
                model = "m",
                apiKey = "key-$i",
                validated = true,
                now = (i + 1).toLong(),
                newId = "p$i",
            )
        }
        assertEquals(20, list.size)
        assertTrue(list.none { it.apiKey == "key-0" })
        assertEquals("key-24", list.first().apiKey)
    }

    @Test
    fun pickInitialProfile_prefersActiveValidated_thenLatestValidated_thenNull() {
        val validatedActive = ProviderProfile(
            id = "active",
            baseUrl = "https://a.test/v1",
            model = "m1",
            apiKey = "key-1",
            lastValidatedAt = 100,
            lastUsedAt = 100,
        )
        val newerOther = ProviderProfile(
            id = "other",
            baseUrl = "https://b.test/v1",
            model = "m2",
            apiKey = "key-2",
            lastValidatedAt = 300,
            lastUsedAt = 300,
        )
        val config = AgentConfig("https://a.test/v1", "m1", "key-1")
        assertEquals("active", pickInitialProfile(config, listOf(newerOther, validatedActive))?.id)

        // 当前生效配置是验证失败后强制保存的（lastValidatedAt=0），应回填最近验证通过的参数
        val forced = ProviderProfile(
            id = "forced",
            baseUrl = "http://localhost:11434/v1",
            model = "qwen2.5:7b",
            apiKey = "random",
            lastValidatedAt = 0,
            lastUsedAt = 500,
        )
        val forcedConfig = AgentConfig("http://localhost:11434/v1", "qwen2.5:7b", "random")
        assertEquals("other", pickInitialProfile(forcedConfig, listOf(forced, newerOther, validatedActive))?.id)

        // 没有任何验证通过记录时返回 null，由调用方回退到当前配置
        val unvalidated = listOf(forced.copy(id = "u1"), profile("u2").copy(lastValidatedAt = 0))
        assertEquals(null, pickInitialProfile(forcedConfig, unvalidated))
    }
}
