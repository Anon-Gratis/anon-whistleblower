package gratis.anon.whistle

/** A single field from the GlobaLeaks Default questionnaire.
 *  We map every server-side field one-to-one so the JSON payload at submission
 *  time has predictable shape.
 *
 *  Field IDs here are arbitrary local keys; the real server-side field IDs are
 *  fetched at submission time from /api/public and matched by label (Phase 2).
 */
data class QuestionnaireField(
    val key: String,
    val labelRes: Int,
    val hintRes: Int,
    val multiLine: Boolean = true,
    val required: Boolean = false,
)

object Questionnaire {
    val FIELDS = listOf(
        QuestionnaireField("summary",             R.string.q_summary_label,             R.string.q_summary_hint,             multiLine = false, required = true),
        QuestionnaireField("detail",              R.string.q_detail_label,              R.string.q_detail_hint,              required = true),
        QuestionnaireField("where",               R.string.q_where_label,               R.string.q_where_hint),
        QuestionnaireField("when",                R.string.q_when_label,                R.string.q_when_hint,                multiLine = false),
        QuestionnaireField("involvement",         R.string.q_involvement_label,         R.string.q_involvement_hint,         multiLine = false),
        QuestionnaireField("evidence_yn",         R.string.q_evidence_yn_label,         R.string.q_evidence_yn_hint,         multiLine = false),
        QuestionnaireField("evidence_desc",       R.string.q_evidence_desc_label,       R.string.q_evidence_desc_hint),
        QuestionnaireField("reported_elsewhere",  R.string.q_reported_elsewhere_yn_label, R.string.q_reported_elsewhere_yn_hint, multiLine = false),
        QuestionnaireField("reported_who",        R.string.q_reported_elsewhere_who_label, R.string.q_reported_elsewhere_who_hint),
        QuestionnaireField("other_outcome",       R.string.q_other_outcome_label,       R.string.q_other_outcome_hint),
        QuestionnaireField("desired_outcome",     R.string.q_desired_outcome_label,     R.string.q_desired_outcome_hint,     required = true),
    )
}
