package com.kmp.filetransfer.perception

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ContentSearcherTest {

    private suspend fun seededIndex(): InMemoryContentIndex {
        val index = InMemoryContentIndex()
        index.upsert(
            listOf(
                IndexedItem(
                    path = "/tmp/storage/beach.jpg", name = "beach.jpg", size = 100, mtime = 1000,
                    kind = ContentKinds.PHOTO, labels = listOf("beach", "sea", "sky", "person"),
                ),
                IndexedItem(
                    path = "/tmp/storage/invoice.png", name = "invoice.png", size = 100, mtime = 2000,
                    kind = ContentKinds.PHOTO, labels = listOf("paper", "document"),
                    ocrText = "增值税发票 金额100元 2026-12-01",
                ),
                IndexedItem(
                    path = "/tmp/storage/contract.pdf", name = "contract.pdf", size = 100, mtime = 3000,
                    kind = ContentKinds.DOCUMENT, docText = "房屋租赁合同 甲方：张三 租金每月3000元",
                ),
                IndexedItem(
                    path = "/tmp/storage/sunset.jpg", name = "sunset.jpg", size = 100, mtime = 4000,
                    kind = ContentKinds.PHOTO, labels = listOf("sunset", "sky"),
                ),
            )
        )
        return index
    }

    @Test
    fun search_chineseLabelExpandsToEnglishTag() = runTest {
        val hits = ContentSearcher(seededIndex()).search("海边")
        assertEquals("beach.jpg", hits.firstOrNull()?.item?.name)
        assertTrue(hits.first().reasons.any { it.contains("标签[beach]") })
    }

    @Test
    fun search_ocrTextMatchesChineseKeyword() = runTest {
        val hits = ContentSearcher(seededIndex()).search("发票")
        assertEquals(listOf("invoice.png"), hits.map { it.item.name })
        assertTrue(hits.single().reasons.any { it.contains("文字命中“发票”") })
    }

    @Test
    fun search_docTextAndKindFilter() = runTest {
        val searcher = ContentSearcher(seededIndex())
        val all = searcher.search("合同")
        assertEquals(listOf("contract.pdf"), all.map { it.item.name })

        val photosOnly = searcher.search("合同", kind = ContentKinds.PHOTO)
        assertTrue(photosOnly.isEmpty())
    }

    @Test
    fun search_sinceFiltersByMtime() = runTest {
        val hits = ContentSearcher(seededIndex()).search("sky", since = 2500)
        assertEquals(listOf("sunset.jpg"), hits.map { it.item.name })
    }

    @Test
    fun search_labelHitScoresHigherThanFilenameHit() = runTest {
        val index = seededIndex()
        // 同名关键词：invoice.png 通过 OCR 文字命中（2 分），另造一个仅文件名命中的条目（1 分）
        index.upsert(
            listOf(
                IndexedItem(
                    path = "/tmp/storage/发票备份.txt", name = "发票备份.txt", size = 10, mtime = 9000,
                    kind = ContentKinds.DOCUMENT,
                )
            )
        )
        val hits = ContentSearcher(index).search("发票")
        assertEquals(listOf("invoice.png", "发票备份.txt"), hits.map { it.item.name })
        assertTrue(hits[0].score > hits[1].score)
        assertTrue(hits[1].reasons.any { it.contains("文件名命中") })
    }

    @Test
    fun search_topKLimitsResults() = runTest {
        val hits = ContentSearcher(seededIndex()).search("sky", topK = 1)
        assertEquals(1, hits.size)
        assertEquals("sunset.jpg", hits.single().item.name) // 同分按时间倒序
    }

    @Test
    fun search_noMatchReturnsEmpty() = runTest {
        assertTrue(ContentSearcher(seededIndex()).search("恐龙").isEmpty())
        assertTrue(ContentSearcher(seededIndex()).search("   ").isEmpty())
    }

    @Test
    fun search_seasonThemeMatchesVisualCues() = runTest {
        val index = seededIndex()
        index.upsert(
            listOf(
                IndexedItem(
                    path = "/tmp/storage/blossom.jpg", name = "blossom.jpg", size = 100, mtime = 5000,
                    kind = ContentKinds.PHOTO, labels = listOf("flower", "petal", "plant", "branch"),
                )
            )
        )
        val springHits = ContentSearcher(index).search("春天")
        assertEquals("blossom.jpg", springHits.firstOrNull()?.item?.name)
        assertTrue(springHits.first().reasons.any { it.contains("标签[") })

        // 语音识别把“春天”转成同音错词，只要包含“樱花”等主题关键词仍能命中
        val voiceHits = ContentSearcher(index).search("搜索一下含有葱樱花的图片")
        assertEquals("blossom.jpg", voiceHits.firstOrNull()?.item?.name)
    }

    @Test
    fun lexicon_expandsSeasonAndBlossomThemes() {
        assertTrue(LabelLexicon.expand("春天").containsAll(listOf("flower", "blossom", "plant")))
        assertTrue(LabelLexicon.expand("樱花").containsAll(listOf("flower", "blossom", "petal")))
        assertEquals("春天", LabelLexicon.stripFillers("找春天的照片"))
        assertTrue(LabelLexicon.matchedKeys("搜索一下含有葱樱花的图片").contains("樱花"))
        assertEquals(listOf("春天"), LabelLexicon.matchedKeys("搜索相册中春天的图片"))
    }

    @Test
    fun lexicon_stripsFillersAndAvoidsSingleCharFalseExpansion() {
        assertEquals("海边", LabelLexicon.stripFillers("找海边的照片"))
        assertTrue(LabelLexicon.expand("海边").contains("beach"))
        // 单字词条只允许精确命中："上海" 不应扩展成 sea/beach
        assertTrue(LabelLexicon.expand("上海").isEmpty())
        assertTrue(LabelLexicon.expand("猫").contains("cat"))
        assertFalse(LabelLexicon.expand("发票").isNotEmpty())
    }
}
