package com.anectico.sdk

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.Collections

public class SurveyQuestionType(
    public val value: String,
) {
    override fun equals(other: Any?): Boolean = other is SurveyQuestionType && other.value == value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = value

    public companion object {
        @JvmField
        public val SINGLE_CHOICE: SurveyQuestionType = SurveyQuestionType("single_choice")

        @JvmField
        public val MULTIPLE_CHOICE: SurveyQuestionType = SurveyQuestionType("multiple_choice")

        @JvmField
        public val RATING: SurveyQuestionType = SurveyQuestionType("rating")

        @JvmField
        public val OPEN_TEXT: SurveyQuestionType = SurveyQuestionType("open_text")
        internal val known: List<SurveyQuestionType> = listOf(SINGLE_CHOICE, MULTIPLE_CHOICE, RATING, OPEN_TEXT)
    }
}

public class SurveyOption internal constructor(
    public val optionId: String,
    public val label: String,
) {
    override fun equals(other: Any?): Boolean =
        other is SurveyOption && other.optionId == optionId && other.label == label

    override fun hashCode(): Int = 31 * optionId.hashCode() + label.hashCode()

    override fun toString(): String = "SurveyOption(optionId=$optionId, label=$label)"
}

public class SurveyScale internal constructor(
    public val min: Int,
    public val max: Int,
    public val lowLabel: String,
    public val highLabel: String,
) {
    override fun equals(other: Any?): Boolean =
        other is SurveyScale &&
            other.min == min &&
            other.max == max &&
            other.lowLabel == lowLabel &&
            other.highLabel == highLabel

    override fun hashCode(): Int = listOf(min, max, lowLabel, highLabel).hashCode()

    override fun toString(): String = "SurveyScale(min=$min, max=$max, lowLabel=$lowLabel, highLabel=$highLabel)"
}

public class SurveyQuestion internal constructor(
    public val questionId: String,
    public val type: SurveyQuestionType,
    public val prompt: String,
    public val required: Boolean,
    public val options: List<SurveyOption> = emptyList(),
    public val scale: SurveyScale? = null,
) {
    private fun fields(): List<Any?> = listOf(questionId, type, prompt, required, options, scale)

    override fun equals(other: Any?): Boolean = other is SurveyQuestion && other.fields() == fields()

    override fun hashCode(): Int = fields().hashCode()

    override fun toString(): String = "SurveyQuestion(questionId=$questionId, type=$type, required=$required)"
}

internal data class SurveyDefinition(
    val id: String,
    val revision: Long,
    val questions: List<SurveyQuestion>,
)

public class SurveyAnswer private constructor(
    public val questionId: String,
    optionIds: List<String>?,
    public val text: String?,
    public val rating: Int?,
) {
    public val optionIds: List<String>? = optionIds?.let { Collections.unmodifiableList(ArrayList(it)) }

    override fun equals(other: Any?): Boolean =
        other is SurveyAnswer &&
            other.questionId == questionId &&
            other.optionIds == optionIds &&
            other.text == text &&
            other.rating == rating

    override fun hashCode(): Int = listOf(questionId, optionIds, text, rating).hashCode()

    override fun toString(): String = "SurveyAnswer(questionId=$questionId)"

    public companion object {
        @JvmStatic
        public fun choice(
            questionId: String,
            optionIds: List<String>,
        ): SurveyAnswer = SurveyAnswer(questionId, optionIds, null, null)

        @JvmStatic
        public fun rating(
            questionId: String,
            rating: Int,
        ): SurveyAnswer = SurveyAnswer(questionId, null, null, rating)

        @JvmStatic
        public fun text(
            questionId: String,
            text: String,
        ): SurveyAnswer = SurveyAnswer(questionId, null, text, null)

        internal fun of(
            questionId: String,
            rating: Int? = null,
            optionIds: List<String>? = null,
            text: String? = null,
        ): SurveyAnswer = SurveyAnswer(questionId, optionIds, text, rating)
    }
}

public class SurveyReceipt internal constructor(
    internal val timestamp: String,
    public val replayed: Boolean,
) {
    public val at: Instant
        get() =
            TimeFmt.parse(timestamp).let { Instant.ofEpochMilli(it.atMs).plusNanos(it.subMillisecondNs.toLong()) }

    override fun equals(other: Any?): Boolean =
        other is SurveyReceipt && other.timestamp == timestamp && other.replayed == replayed

    override fun hashCode(): Int = 31 * timestamp.hashCode() + replayed.hashCode()

    override fun toString(): String = "SurveyReceipt(at=$timestamp, replayed=$replayed)"
}

public class SurveyDeliveryResult internal constructor(
    public val status: DeliveryStatus,
    public val receipt: SurveyReceipt? = null,
    public val failure: DeliveryFailure? = null,
) {
    override fun equals(other: Any?): Boolean =
        other is SurveyDeliveryResult && other.status == status && other.receipt == receipt && other.failure == failure

    override fun hashCode(): Int = listOf(status, receipt, failure).hashCode()

    override fun toString(): String = "SurveyDeliveryResult(status=$status, receipt=$receipt, failure=$failure)"

    internal companion object {
        fun of(failure: ApplicationFailure): SurveyDeliveryResult =
            SurveyDeliveryResult(failure.status, failure = failure.public())
    }
}

public class SurveyOffersResult internal constructor(
    public val status: DeliveryStatus,
    offers: List<SurveyOffer> = emptyList(),
    public val failure: DeliveryFailure? = null,
) {
    public val offers: List<SurveyOffer> = Collections.unmodifiableList(ArrayList(offers))

    override fun toString(): String = "SurveyOffersResult(status=$status, offers=${offers.size}, failure=$failure)"

    internal companion object {
        fun of(failure: ApplicationFailure): SurveyOffersResult =
            SurveyOffersResult(failure.status, failure = failure.public())
    }
}

internal object SurveyProtocol {
    private val stableID = Regex("[a-z][a-z0-9_]{0,31}")
    private val types =
        SurveyQuestionType.known.associateBy { "SURVEY_QUESTION_TYPE_${it.value.uppercase(java.util.Locale.ROOT)}" }

    fun deliveryID(value: String) =
        require(
            value.length in 1..128 &&
                value.all {
                    it in '!'..'~'
                },
        ) { "invalid delivery ID" }

    fun context(request: JSONObject) {
        ApplicationProtocol.captureIdentifier(request.string("distinct_id"))
        listOf(
            "shown_id",
            "response_id",
            "dismissal_id",
        ).filter(request::has).forEach { deliveryID(request.string(it)) }
        if (request.has("environment")) {
            require(request.string("environment").toByteArray().size <= 200) {
                "environment exceeds bound"
            }
        }
        if (request.has("session_id")) ApplicationProtocol.captureIdentifier(request.string("session_id"))
        require(revision(request.get("revision")) > 0) { "invalid revision" }
    }

    fun eligible(bytes: ByteArray): List<SurveyDefinition> {
        val obj = ApplicationProtocol.objectBody(bytes)
        val array = obj.getJSONArray("surveys")
        require(array.length() <= 3) { "too many offers" }
        val definitions = (0 until array.length()).map { definition(array.getJSONObject(it)) }
        require(definitions.map { it.id }.toSet().size == definitions.size) { "duplicate survey" }
        return Collections.unmodifiableList(definitions)
    }

    fun definition(obj: JSONObject): SurveyDefinition {
        require(
            obj.keys().asSequence().all { it in setOf("id", "revision", "questions") },
        ) { "unexpected offer content" }
        val id = obj.string("id")
        deliveryID(id)
        val revision = revision(obj.get("revision"))
        val array = obj.getJSONArray("questions")
        require(array.length() in 1..10) { "invalid question count" }
        val questions = (0 until array.length()).map { question(array.getJSONObject(it)) }
        require(questions.map { it.questionId }.toSet().size == questions.size) { "duplicate question" }
        return SurveyDefinition(id, revision, Collections.unmodifiableList(questions))
    }

    private fun revision(value: Any): Long {
        val text = value.toString()
        require((value is String || value is Number) && text.matches(Regex("[0-9]+"))) { "invalid revision" }
        return text.toLong().also { require(it > 0) { "revision must be positive" } }
    }

    private fun question(obj: JSONObject): SurveyQuestion {
        val id = obj.string("id")
        require(stableID.matches(id)) { "invalid question ID" }
        val rawType = obj.get("type")
        val numericType =
            (rawType as? Number)?.let {
                val number = ApplicationProtocol.integer(it)
                require(number in 1L..4L) { "unknown question type" }
                SurveyQuestionType.known[(number - 1).toInt()]
            }
        val type = types[rawType] ?: numericType
        require(type != null) { "unknown question type" }
        val prompt = obj.get("prompt")
        require(prompt is String && prompt.isNotBlank() && characters(prompt) <= 500) { "invalid prompt" }
        val required = ApplicationProtocol.optionalBoolean(obj, "required") ?: false
        val options = options(obj)
        val scale = scale(obj)
        when (type) {
            SurveyQuestionType.SINGLE_CHOICE, SurveyQuestionType.MULTIPLE_CHOICE ->
                require(
                    options.size in 2..12 &&
                        options
                            .map {
                                it.optionId
                            }.toSet()
                            .size == options.size &&
                        scale == null,
                ) { "invalid choices" }
            SurveyQuestionType.RATING -> require(scale != null && options.isEmpty()) { "missing scale" }
            else -> require(scale == null && options.isEmpty()) { "invalid text question" }
        }
        return SurveyQuestion(id, type, prompt, required, Collections.unmodifiableList(options), scale)
    }

    private fun options(obj: JSONObject): List<SurveyOption> =
        obj.optJSONArray("options")?.let { array ->
            (0 until array.length()).map { index ->
                val option = array.getJSONObject(index)
                val optionID = option.string("id")
                val label = option.get("label")
                require(
                    stableID.matches(optionID) && label is String && label.isNotBlank() && characters(label) <= 200,
                ) { "invalid option" }
                SurveyOption(optionID, label)
            }
        } ?: emptyList()

    private fun scale(obj: JSONObject): SurveyScale? =
        obj.optJSONObject("scale")?.let {
            val min = if (it.has("min")) ApplicationProtocol.integer(it.get("min")) else 0L
            val max = ApplicationProtocol.integer(it.get("max"))
            val low = if (it.has("low_label")) it.get("low_label") else ""
            val high = if (it.has("high_label")) it.get("high_label") else ""
            require(
                min in 0L..1L &&
                    max > min &&
                    max <= 10 &&
                    low is String &&
                    high is String &&
                    characters(low) <= 200 &&
                    characters(high) <= 200,
            ) { "invalid rating scale" }
            SurveyScale(min.toInt(), max.toInt(), low, high)
        }

    fun answers(
        definition: SurveyDefinition,
        raw: JSONArray,
    ): JSONArray {
        require(raw.length() <= 10) { "too many answers" }
        val given = LinkedHashMap<String, JSONObject>()
        for (index in 0 until raw.length()) {
            val answer = raw.getJSONObject(index)
            val id = answer.string("question_id")
            require(
                definition.questions.any { it.questionId == id } && given.put(id, answer) == null,
            ) { "unknown or duplicate answer" }
            require(
                answer.keys().asSequence().all { it in setOf("question_id", "rating", "text", "option_ids") },
            ) { "invalid answer field" }
        }
        val answers = definition.questions.mapNotNull { answer(it, given[it.questionId]) }
        require(answers.isNotEmpty()) { "empty response" }
        return JSONArray(answers)
    }

    private fun answer(
        question: SurveyQuestion,
        answer: JSONObject?,
    ): JSONObject? {
        if (answer == null) {
            require(!question.required) { "required answer absent" }
            return null
        }
        val hasRating = answer.has("rating") && !answer.isNull("rating")
        val options = answer.optJSONArray("option_ids")
        val hasOptions = options != null && options.length() > 0
        val hasText = answer.has("text") && answer.get("text") is String && answer.string("text").isNotBlank()
        if (!hasRating && !hasOptions && !hasText) {
            require(!question.required) { "required answer absent" }
            return null
        }
        val out = JSONObject().put("question_id", question.questionId)
        when (question.type) {
            SurveyQuestionType.SINGLE_CHOICE, SurveyQuestionType.MULTIPLE_CHOICE -> {
                require(hasOptions && !hasRating && !hasText) { "expected options only" }
                out.put("option_ids", selectedOptions(question, requireNotNull(options)))
            }
            SurveyQuestionType.RATING -> {
                require(hasRating && !hasOptions && !hasText) { "expected rating only" }
                val rating = ApplicationProtocol.integer(answer.get("rating"))
                require(
                    rating in requireNotNull(question.scale).min..question.scale.max.toLong(),
                ) { "rating outside scale" }
                out.put("rating", rating)
            }
            else -> {
                require(hasText && !hasRating && !hasOptions) { "expected text only" }
                out.put("text", answerText(answer.string("text")))
            }
        }
        return out
    }

    private fun selectedOptions(
        question: SurveyQuestion,
        options: JSONArray,
    ): JSONArray {
        val ids = (0 until options.length()).map { options.get(it) as String }
        require(
            ids.toSet().size == ids.size &&
                ids.all { id ->
                    question.options.any { it.optionId == id }
                },
        ) { "invalid options" }
        require(
            question.type != SurveyQuestionType.SINGLE_CHOICE || ids.size == 1,
        ) { "single choice requires one option" }
        return JSONArray(question.options.filter { it.optionId in ids }.map { it.optionId })
    }

    private fun answerText(raw: String): String {
        val text = raw.replace(Regex("[\\n\\r\\t\\u000b\\u000c\\u0085]"), " ").trim()
        require(
            text.none { Character.isISOControl(it) } && text.isNotEmpty() && characters(text) <= 2000,
        ) { "invalid text" }
        return text
    }

    fun wireAnswers(answers: List<SurveyAnswer>): JSONArray =
        JSONArray(
            answers.map { answer ->
                JSONObject().put("question_id", answer.questionId).apply {
                    answer.rating?.let { put("rating", it) }
                    answer.optionIds?.let { put("option_ids", JSONArray(it)) }
                    answer.text?.let { put("text", it) }
                }
            },
        )

    fun receipt(
        bytes: ByteArray,
        operation: String,
    ): SurveyReceipt {
        val obj = ApplicationProtocol.objectBody(bytes)
        val field =
            when (operation) {
                "shown" -> "shown_at"
                "responses" -> "responded_at"
                "dismissals" -> "dismissed_at"
                else -> error("unknown operation")
            }
        val at = obj.string(field)
        ApplicationProtocol.timestamp(at)
        return SurveyReceipt(at, ApplicationProtocol.optionalBoolean(obj, "replayed") ?: false)
    }

    private fun characters(value: String): Int {
        var index = 0
        while (index < value.length) {
            val char = value[index++]
            require(!char.isLowSurrogate()) { "invalid Unicode" }
            if (char.isHighSurrogate()) {
                require(
                    index < value.length && value[index++].isLowSurrogate(),
                ) { "invalid Unicode" }
            }
        }
        return value.codePointCount(0, value.length)
    }
}
