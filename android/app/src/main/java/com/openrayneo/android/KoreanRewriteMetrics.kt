// SPDX-License-Identifier: MIT
// Adapted from epoko77-ai/im-not-ai@06e8c3d63007343b04bc2640420b551dce3d27c0: metrics.py, metrics_v2.py and prepare_monolith_input.py.
/*
MIT License

Copyright (c) 2026 epoko77-ai

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
*/
package com.openrayneo.android

/** Raw observations, not AI-authorship detection. No uncalibrated risk score. */
internal object KoreanRewriteMetrics {
    data class Snapshot(val sentenceCount: Int, val commaInclusion: Double,
        val commasPerSentence: Double, val endingCommaRate: Double,
        val commaSegmentLength: Double, val lexicalDiversity: Double,
        val nominalizerDensity: Double, val endingDiversity: Double,
        val declarativeConcentration: Double, val daStreaks: Int,
        val counts: Map<String, Int>, val active: List<String>,
        val lexicalDensity: Double, val inanimateSubjectRate: Double,
        val pronounDensity: Double, val deulOveruseRate: Double,
        val nestedClauseCount: Int, val progressiveAspectRate: Double)
    private val quotes = Regex("""("[^"\n]+"|“[^”\n]+”|‘[^’\n]+’|「[^」\n]+」|『[^』\n]+』|(?<![A-Za-z0-9])'[^'\n]+'(?![A-Za-z0-9]))""")
    private val protectedSpans = Regex("(?:\u0060{3})[\\s\\S]*?(?:\u0060{3}|$)|\u0060[^\u0060\\n]+\u0060|https?://\\S+")
    private val sentenceSplit = Regex("""(?<=[.!?。])\s+|\n""")
    private val paragraphSplit = Regex("""\n\s*\n""")
    private val whitespace = Regex("""\s+""")
    private val punctuation = Regex("[.,!?;:()\\[\\]{}\"'\u0060~、。“”‘’\\-]+")
    private val digitComma = Regex("""(?<=\d),(?=\d)""")
    private val connective = Regex("""(?:고|며|지만|면서|아서|어서)(?=[\s,.!?、。]|$)""")
    private val endingComma = Regex("""(?:고|며|지만|면서|아서|어서)\s*,""")
    private val doublePassive = Regex("""(?:되어|잊혀|보여|쓰여|닫혀|열려|불려|놓여)(?:지|진|질|짐|졌|져)|여(?:지다|진다|졌다|진)""")
    private val doubleParticle = Regex("""(?:에서의|에로의|으로의|에의|으로부터의|로부터의)""")
    private val passiveGap = """(?:(?!\S*[.,!?…;:]["'”’)\]」』》〉]*\s)\S+[^\S\n]+){0,3}?"""
    private val passiveSurfaces = listOf("어", "아", "여", "혀", "려", "해", "워")
        .flatMap { pre -> listOf("지", "진", "질", "짐", "졌", "져").map { pre + it } }.joinToString("|")
    private val passiveBoundary = """(?=\s|["'”’()\[\].,!?…;:「」『』《》〈〉]|$)"""
    private val byPassive = Regex("""에\s*의(?:해|하여)[^\S\n]+""" + passiveGap + """\S*?(?:""" +
        """(?:되|받|당하)(?:다|었|았|어|는|은|을|고|며|면|지|기|까|던|자|어서)|된다|됐|당한다|당했|됩니다|됩니까""" +
        """|(?:됨|된|될|되어|당한|당할|""" + passiveSurfaces + """)(?:지|고|며|까|으로써|으로|지만|데)?""" + passiveBoundary +
        """|(?:""" + passiveSurfaces + """)(?:다|는|던|자|기|까|고|며|면|서|음|었|았|지|만))""")
    private val antithesis = Regex("""(?:가|이)\s*아니라|이기\s*이전에|되기\s*이전에|이기보다""")
    private val ending = Regex("""([가-힣]{1,2})[.!?]\s*$""")
    private val progressive = Regex("""(?:되|지)고\s*있(?:다|으며|고|는)""")
    private val progressiveAll = Regex("""고\s*있(?:다|었|는|을|던|는다|음|었음|으며|었으며|고|어|어서|으니|기|기에|는지|을지|겠다|겠음)""")
    private val pronoun = Regex("""(?:그녀(?:는|가|를|의|에게|와|도|만)?|그것(?:은|이|을|의|에|에게)?|그들(?:은|이|을|의|에게|과|도)?|그(?:는|가|를|의|에게|와|도|만)(?=\s|[.,!?]|$))""")
    private val sentenceHeading = Regex("""^[ \t]{0,3}#{2,6}[ \t]+(.+?)[ \t]*#*[ \t]*$""", RegexOption.MULTILINE)
    private val headingNumber = Regex("""^(?:\d+(?:\.\d+)*|[IVXⅠ-Ⅹ]+)[.)]?\s*""")
    private val declarativeHeading = Regex("""(?:[는한된있없였었했겠진난온간졌렸왔이운인친낸본둔준쓴든딘른]다|[어아해에예세워줘봐]요|죠|하라|하자|합시다|니다)[.!…"”']*$""")
    private val daHeading = Regex("""[가-힣]다[.!…"”']*$""")
    private val daNouns = setOf("바다","캐나다","판다","소다","네바다","플로리다","우간다","르완다","그레나다")
    private val headingDecoration = Regex("\\*\\*|__|\u0060")
    private val ordinal = Regex("""(?:^|[.!?]\s+|\n)\s*(?:첫째|둘째|셋째|넷째|다섯째|(?:첫|두|세|네|다섯)\s*번째)\s*[,는로]""", RegexOption.MULTILINE)
    private val cleft = Regex("""(?:필요|중요)한\s*것은|(?:문제는|핵심은|관건은|답은)\s+[^.?!\n]{0,50}(?:점이다|것이다|데\s*있다)""")
    private val reasonEnd = Regex("""이유(?:다|이다|입니다)\.""")
    private val emptySlot = Regex("""과제도\s*(?:남아\s*있다|남았다|뚜렷하다)|한계도\s*분명하다|아쉬운\s*점도\s*있다""")
    private val sensory = Regex("""(?:진단|경고|분석|통계|현실|숫자|전망|결론)[은는이가]\s*(?:서늘하|아프|차갑|뜨겁|묵직하|섬뜩하)""")
    private val metaphor = Regex("""(쥐|쥘|움켜쥐|끌어안|짊어지|떠받치|끌고\s*가|붙들)""")
    private val genericDuty = Regex("""(?:확대|강화|개선|확보|마련|구축)(?:해야|하[여어]야|가\s*필요)""")
    private val pivotVariant = Regex("""(?:^|[.!?]\s+)(?:요약하면|요컨대|종합하면|정리하자면|결론부터\s*(?:말씀드리면|말하자면|말하면))""", RegexOption.MULTILINE)
    private val pivots = listOf("결론적으로", "따라서", "이를 통해", "그러므로")
    private val balance = listOf("양쪽 모두", "두 가지 모두", "장점도 있지만", "신중하게", "균형")
    private val haveMake = listOf("가지고 있다", "가지고있다", "가지고 있는", "가지고있는", "가지고 있었", "가지고있었", "가지고 있으", "가지고있으", "갖고 있다", "갖고있다", "갖고 있는", "갖고있는", "을 가지다", "를 가지다", "을 가졌", "를 가졌", "을 가진다", "를 가진다", "을 만들다", "를 만들다", "을 만들었", "를 만들었", "을 만들어 낸", "를 만들어 낸", "을 만들어낸", "를 만들어낸", "회의를 가지", "회의를 가졌", "한번 봄을 가지", "결정을 내리", "결정을 내렸")
    private val deul = listOf("데이터들", "정보들", "결과들", "연구들", "아이디어들", "방법들", "문제들", "의견들", "시스템들", "기술들", "사실들", "사례들", "이론들", "개념들", "현상들", "특징들", "요소들", "원인들", "영향들", "변화들", "기능들", "조건들", "기준들", "관점들", "원리들")

    private val inanimateSubjects = setOf("연구", "데이터", "분석", "결과", "시스템", "기술", "사례", "현상", "이론", "정책", "보고서", "AI", "인공지능", "모델", "알고리즘", "변화", "위기", "혁신", "사회", "경제")
    private val universalVerbs = listOf("보여준다", "보여줬다", "보여주는", "시사한다", "시사하는", "만든다", "만들어", "드러낸다", "드러냈다", "드러내는", "제시한다", "제시했다", "나타낸다", "나타냈다", "나타내는", "증명한다", "증명했다", "말해준다", "말해주는", "의미한다", "의미하는", "가져온다", "가져왔다", "가져오는")
    private val contentStop = setOf("그리고", "그러나", "하지만", "또한", "또는", "혹은", "즉", "예를", "예컨대", "이는", "이것은", "그것은", "그러므로", "따라서")
    private val contentEndings = listOf("한다", "된다", "이다", "했다", "였다", "었다", "답다", "스럽다", "롭다", "하다", "되다")
    private val nested = Regex("""[가-힣]+(?:ㄴ|는|ㄹ|던|한|된|할|될|온|간)\s+[가-힣]""")
    private val nestedHead = Regex("""(?<![가-힣])[가-힣]+(?:ㄴ|는|ㄹ|던|한|된|할|될|온|간)\s+[가-힣]""")

    private fun mask(text: String): String {
        fun blank(value: String) = value.map { if (it == '\n') '\n' else ' ' }.joinToString("")
        return quotes.replace(protectedSpans.replace(text) { blank(it.value) }) { blank(it.value) }
    }
    private fun tokens(text: String) = whitespace.split(text.trim()).filter { it.isNotEmpty() }
    private fun words(text: String) = tokens(text).map { punctuation.replace(it, "") }.filter { it.isNotEmpty() }
    private fun Regex.count(text: String) = findAll(text).count()
    private fun occurrences(text: String, values: List<String>): Int = values.sumOf { v ->
        var count = 0
        var pos = text.indexOf(v)
        while (pos >= 0) { count++; pos = text.indexOf(v, pos + v.length) }
        count
    }
    private fun ratio(a: Int, b: Int) = if (b == 0) 0.0 else a.toDouble() / b
    private fun headingCount(text: String) = sentenceHeading.findAll(text).count { m ->
        val title = headingNumber.replaceFirst(headingDecoration.replace(m.groupValues[1], "").trim(), "").trim()
        val parts = tokens(title)
        declarativeHeading.containsMatchIn(title) || (parts.size >= 2 &&
            daHeading.containsMatchIn(parts.last()) &&
            parts.last().trimEnd('.', '!', '…', '"', '”', '\'') !in daNouns)
    }

    private fun lexicalDensity(words: List<String>): Double = ratio(words.count { word ->
        word.length >= 2 && word !in contentStop &&
            (word.last() in "성적화도력감원" || contentEndings.any { word.endsWith(it) })
    }, words.size)

    private fun inanimateSubjectRate(sentences: List<String>): Double = ratio(sentences.count { sentence ->
        val w = words(sentence)
        val head = w.firstOrNull() ?: return@count false
        val stem = if (head.length > 1 && head.last() in "은는이가도") head.dropLast(1) else head
        (stem in inanimateSubjects || (stem.length >= 2 && stem.last() in "성적화도력감원")) &&
            w.drop(1).any { token -> universalVerbs.any { it in token } }
    }, sentences.size)

    private fun nestedCount(sentence: String): Int {
        // Upstream _count_nonoverlap: don't restart a greedy pattern at
        // every syllable of a long unbroken Hangul word.
        var pos = 0
        var count = 0
        while (pos < sentence.length) {
            val match = nested.matchAt(sentence, pos) ?: nestedHead.find(sentence, pos) ?: break
            count++
            pos = match.range.last + 1
        }
        return count
    }

    fun measure(source: String): Snapshot {
        val text = mask(source)
        val commaText = digitComma.replace(text, "")
        val sentences = sentenceSplit.split(text.trim()).map { it.trim() }.filter { it.isNotEmpty() }
        val paragraphs = paragraphSplit.split(text).filter { it.isNotBlank() }
        val allWords = words(text)
        val ends = sentences.mapNotNull { ending.find(it)?.groupValues?.get(1) }
        val commaSentences = sentenceSplit.split(commaText.trim()).filter { it.isNotBlank() }
        val segments = commaSentences.flatMap { it.split(',') }.filter { it.isNotBlank() }.map { tokens(it).size }
        val nominalizers = allWords.count { it.length >= 2 && it.last() in "성적화" &&
            it !in setOf("있는화", "되는화", "맞아", "와서") }
        val declarative = sentences.count { words(it).lastOrNull()?.let { w ->
            listOf("한다","된다","이다").any { w.endsWith(it) }
        } == true }
        var run = 0
        var streaks = 0
        for (s in sentences) {
            if (words(s).lastOrNull()?.endsWith("다") == true) run++
            else { if (run >= 4) streaks++; run = 0 }
        }
        if (run >= 4) streaks++
        val counts = linkedMapOf(
            "double_passive" to doublePassive.count(text),
            "by_passive" to byPassive.count(text),
            "have_make" to occurrences(text, haveMake),
            "double_particle" to doubleParticle.count(text),
            "conclusion_pivot" to occurrences(text, pivots),
            "safe_balance" to occurrences(text, balance),
            "connective_comma" to endingComma.count(commaText),
            "antithesis" to antithesis.count(text),
            "pronoun" to pronoun.count(text),
            "inanimate_plural" to allWords.count { w -> deul.any { d ->
                w == d || (w.startsWith(d) && w.length - d.length in 1..2 &&
                    w.drop(d.length).all { it in '가'..'힣' })
            } },
            "declarative_heading" to headingCount(text),
            "ordinal" to ordinal.count(text),
            "cleft" to cleft.count(text),
            "reason_end" to reasonEnd.count(text),
            "empty_slot" to emptySlot.count(text),
            "sensory" to sensory.count(text),
            "generic_duty" to genericDuty.count(text),
            "pivot_variant" to pivotVariant.count(text),
            "nominalizer" to nominalizers
        )
        val active = linkedSetOf<String>()
        fun flag(id: String, key: String, minimum: Int) {
            if (counts.getValue(key) >= minimum) active.add(id)
        }
        flag("A-8","double_passive",1)
        flag("A-9","by_passive",1)
        flag("A-7","have_make",2)
        flag("A-19","double_particle",1)
        flag("C-11","connective_comma",6)
        flag("C-8","antithesis",2)
        flag("D-8","cleft",2)
        flag("D-10","reason_end",2)
        flag("D-12","empty_slot",1)
        flag("D-14","sensory",1)
        flag("F-7","generic_duty",3)
        flag("F-4","nominalizer",13)
        if (counts.getValue("conclusion_pivot") + counts.getValue("pivot_variant") > 3) active.add("D-1")
        if (paragraphs.any { progressive.count(it) >= 3 }) active.add("A-20")
        val roots = metaphor.findAll(text).map { if (it.value == "쥘") "쥐" else it.value }
            .groupingBy { it }.eachCount()
        if (roots.values.any { it >= 3 }) active.add("D-14")
        if (streaks > 0) active.add("E-2")
        // A-17 and G-3 are held upstream. Pronoun, ordinal and heading counters
        // are observations only, not automatic permission to rewrite.
        return Snapshot(sentences.size, ratio(commaSentences.count { ',' in it }, commaSentences.size),
            ratio(commaSentences.sumOf { s -> s.count { it == ',' } }, commaSentences.size),
            ratio(counts.getValue("connective_comma"), connective.count(commaText)),
            if (segments.isEmpty()) 0.0 else segments.average(),
            ratio(allWords.toSet().size, allWords.size), ratio(nominalizers, allWords.size),
            ratio(ends.toSet().size, ends.size), ratio(declarative, sentences.size),
            streaks, counts, active.toList(), lexicalDensity(allWords),
            inanimateSubjectRate(sentences),
            paragraphs.mapNotNull { paragraph ->
                val n = words(paragraph).size
                if (n == 0) null else ratio(pronoun.count(paragraph), n)
            }.let { if (it.isEmpty()) 0.0 else it.average() },
            ratio(counts.getValue("inanimate_plural"), allWords.size),
            sentences.count { nestedCount(it) >= 3 },
            ratio(sentences.sumOf { progressiveAll.count(it) }, sentences.size))
    }

    fun hints(source: String): String {
        if (source.isBlank() || source.length > 2000) return ""
        val snapshot = measure(source)
        if (snapshot.active.isEmpty()) return ""
        val result = StringBuilder("\n[문체 점검] 다음은 원문의 표층 후보입니다. 원래 의도·문서 구조·서법이 우선이며 기계적 제거 금지.")
        var added = 0
        for (id in snapshot.active) {
            val rule = KoreanRewriteTaxonomy.fastRule(id) ?: continue
            val line = "\n- " + id + " " + rule
            if (added >= 6 || result.length + line.length + 20 > 1200) continue
            result.append(line)
            added++
        }
        return if (added == 0) "" else result.append("\n[문체 점검 끝]").toString()
    }
}
