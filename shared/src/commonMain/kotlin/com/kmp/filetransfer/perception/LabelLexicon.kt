package com.kmp.filetransfer.perception

/**
 * 中文关键词 → 英文图片标签词典（Tier 1 检索的桥梁）。
 *
 * ML Kit / Vision 的标签体系是英文封闭词表（beach / cat / dog ...），
 * 用户与模型说中文（"海边""发票"），所以检索前把中文词扩展到对应英文标签词再匹配。
 * 词典是纯数据、可增量扩充；P-C（CLIP 跨模态向量）落地后可弱化对词典的依赖。
 *
 * 匹配规则：
 * - 精确命中：token 与词条完全相同 → 直接返回该词条扩展
 * - 包含命中：token 包含某个长度 >= 2 的词条（如"找海边的照片"包含"海边"）→ 合并扩展
 *   （单字词条只允许精确命中，避免"上海"误扩展为 sea/beach）
 */
object LabelLexicon {

    private val entries: Map<String, List<String>> = mapOf(
        // 海边 / 水域
        "海边" to listOf("beach", "sea", "ocean", "coast", "shore", "seaside", "sand"),
        "海滩" to listOf("beach", "sea", "ocean", "coast", "sand", "shore"),
        "海景" to listOf("beach", "sea", "ocean", "coast", "water"),
        "大海" to listOf("ocean", "sea", "water", "beach"),
        "海" to listOf("sea", "ocean", "beach", "coast"),
        "沙滩" to listOf("beach", "sand", "shore", "coast"),
        "河" to listOf("river", "water", "stream", "lake"),
        "河流" to listOf("river", "water", "stream"),
        "湖" to listOf("lake", "water", "river", "pond"),
        "湖泊" to listOf("lake", "water", "river", "pond"),
        "船" to listOf("boat", "ship", "vessel", "water"),
        "小船" to listOf("boat", "ship", "vessel", "water"),
        // 天空 / 天气 / 自然
        "夕阳" to listOf("sunset", "sunrise", "dusk", "evening", "sky"),
        "日落" to listOf("sunset", "dusk", "evening", "sky"),
        "日出" to listOf("sunrise", "dawn", "morning", "sky"),
        "天空" to listOf("sky", "cloud", "blue"),
        "蓝天" to listOf("sky", "cloud", "blue"),
        "云" to listOf("cloud", "sky"),
        "云朵" to listOf("cloud", "sky"),
        "山" to listOf("mountain", "hill", "peak"),
        "高山" to listOf("mountain", "peak", "hill"),
        "爬山" to listOf("mountain", "hiking", "hill"),
        "森林" to listOf("forest", "tree", "wood", "woods"),
        "树" to listOf("tree", "plant", "wood"),
        "树木" to listOf("tree", "plant", "wood", "forest"),
        "花" to listOf("flower", "plant", "flora"),
        "花朵" to listOf("flower", "plant", "flora"),
        "鲜花" to listOf("flower", "plant", "flora"),
        "樱花" to listOf("flower", "blossom", "petal", "branch", "plant", "cherry blossom"),
        "桃花" to listOf("flower", "blossom", "petal", "branch", "plant"),
        "梅花" to listOf("flower", "blossom", "petal", "branch", "plant"),
        // 季节/主题词：标签体系里没有“春天/秋天”这类抽象词，映射到对应画面线索
        "春天" to listOf("spring", "flower", "blossom", "petal", "plant", "flora", "branch", "garden"),
        "春季" to listOf("spring", "flower", "blossom", "petal", "plant", "flora", "branch", "garden"),
        "春" to listOf("spring", "flower", "blossom", "petal", "plant", "flora", "branch"),
        "夏天" to listOf("summer", "beach", "sea", "ocean", "sky", "tree", "plant"),
        "夏季" to listOf("summer", "beach", "sea", "ocean", "sky", "tree", "plant"),
        "秋天" to listOf("autumn", "fall", "leaf", "tree", "plant", "orange"),
        "秋季" to listOf("autumn", "fall", "leaf", "tree", "plant", "orange"),
        "冬天" to listOf("winter", "snow", "ice", "cold"),
        "冬季" to listOf("winter", "snow", "ice", "cold"),
        "草地" to listOf("grass", "field", "meadow", "plant", "lawn"),
        "田野" to listOf("field", "farm", "landscape", "grass"),
        "沙漠" to listOf("desert", "sand", "dune"),
        "雪" to listOf("snow", "winter", "ice"),
        "下雪" to listOf("snow", "winter", "ice"),
        "雪景" to listOf("snow", "winter", "ice", "landscape"),
        // 动物 / 人物
        "猫" to listOf("cat", "kitten", "feline", "pet", "animal"),
        "猫咪" to listOf("cat", "kitten", "pet", "animal"),
        "小猫" to listOf("cat", "kitten", "pet", "animal"),
        "狗" to listOf("dog", "puppy", "canine", "pet", "animal"),
        "狗狗" to listOf("dog", "puppy", "pet", "animal"),
        "小狗" to listOf("dog", "puppy", "pet", "animal"),
        "鸟" to listOf("bird", "animal", "wildlife"),
        "动物" to listOf("animal", "pet", "wildlife"),
        "人" to listOf("person", "people", "human", "face", "portrait"),
        "人物" to listOf("person", "people", "portrait", "face"),
        "自拍" to listOf("selfie", "face", "person", "portrait"),
        // 食物 / 物品
        "食物" to listOf("food", "dish", "cuisine", "meal"),
        "美食" to listOf("food", "dish", "cuisine", "meal"),
        "水果" to listOf("fruit", "food", "apple", "produce"),
        "电脑" to listOf("computer", "laptop", "technology", "screen"),
        "手机" to listOf("phone", "smartphone", "mobile", "technology"),
        "书" to listOf("book", "paper", "publication"),
        "书本" to listOf("book", "paper", "publication"),
        // 交通 / 建筑 / 场景
        "车" to listOf("car", "vehicle", "automobile", "sedan", "truck"),
        "汽车" to listOf("car", "vehicle", "automobile", "sedan", "truck"),
        "自行车" to listOf("bicycle", "bike", "cycle"),
        "飞机" to listOf("aircraft", "airplane", "plane", "sky"),
        "建筑" to listOf("building", "architecture", "house", "structure"),
        "房子" to listOf("house", "home", "building", "architecture"),
        "城市" to listOf("city", "urban", "building", "street", "skyline"),
        "街道" to listOf("street", "road", "city", "urban"),
        "桥" to listOf("bridge", "structure", "architecture"),
        "桥梁" to listOf("bridge", "structure", "architecture"),
        "夜景" to listOf("night", "nightscape", "dark", "city", "skyline"),
        "夜晚" to listOf("night", "dark", "evening"),
        "室内" to listOf("indoor", "room", "interior", "furniture"),
        "房间" to listOf("room", "indoor", "interior", "furniture", "home"),
        "桌子" to listOf("table", "furniture", "desk"),
    )

    private val prefixes = listOf("帮我找", "找一下", "帮我", "查找", "搜索", "找", "查", "看看", "关于", "有关")
    private val suffixes = listOf(
        "的照片", "的图片", "的相片", "相关文件", "相关文档",
        "照片", "图片", "相片", "文件", "文档", "相关", "的"
    )

    /** 去掉口语化的指令前后缀："找海边的照片" → "海边" */
    fun stripFillers(raw: String): String {
        var t = raw.trim().lowercase()
        var changed = true
        while (changed && t.isNotEmpty()) {
            changed = false
            for (p in prefixes) {
                if (t.startsWith(p) && t.length > p.length) {
                    t = t.removePrefix(p)
                    changed = true
                }
            }
            for (s in suffixes) {
                if (t.endsWith(s) && t.length > s.length) {
                    t = t.removeSuffix(s)
                    changed = true
                }
            }
        }
        return t
    }

    /** 把中文 token 扩展为英文标签词列表；未命中返回空 */
    fun expand(token: String): List<String> {
        val t = normalize(token)
        if (t.isEmpty()) return emptyList()
        entries[t]?.let { return it }
        val keys = matchedKeys(t)
        if (keys.isEmpty()) return emptyList()
        return keys.flatMap { entries.getValue(it) }.distinct()
    }

    /** token 中包含的词典词条（多字词条才允许包含匹配） */
    fun matchedKeys(token: String): List<String> {
        val t = normalize(token)
        if (t.isEmpty()) return emptyList()
        if (entries.containsKey(t)) return listOf(t)
        return entries.keys.filter { it.length >= 2 && t.contains(it) }
    }

    private fun normalize(token: String): String =
        token.trim().lowercase().trim(',', '，', '。', '.', '?', '？', '!', '！', '、', ';', '；', ':', '：', '"', '“', '”', '(', ')', '（', '）')
}
