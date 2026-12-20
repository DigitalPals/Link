package nl.digitalpals.link.ui

import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import nl.digitalpals.link.api.Vocabulary
import nl.digitalpals.link.domain.TranscriptRules
import nl.digitalpals.link.domain.VocabularyRules
import nl.digitalpals.link.store.VocabularyView
import nl.digitalpals.link.ui.theme.LinkTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Corrections, Update summary and the vocabulary on screen (docs/transcripts.md; made-up names). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "w412dp-h915dp-xhdpi")
class TranscriptEditScreensTest {
    @get:Rule
    val compose = createComposeRule()

    private fun show(content: @Composable () -> Unit) {
        compose.setContent { LinkTheme(darkTheme = false, dynamicColor = false) { content() } }
    }

    private val first = UiFixtures.TRANSCRIPT.segments[0].text

    @Test
    fun aReadOnlyTranscriptOffersNoEditing() {
        show { TranscriptScreen(UiFixtures.transcript(), onBack = {}) }
        compose.onNodeWithText(TranscriptRules.EDIT).assertDoesNotExist()
        compose.onNodeWithText(TranscriptRules.UPDATE_SUMMARY).assertDoesNotExist()
        // Nor a Correct action for TalkBack.
        compose.onNodeWithText(first).performScrollTo()
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions)).fetchSemanticsNodes().let { assertTrue(it.isEmpty()) }
    }

    @Test
    fun editShowsAPencilOnEveryLineAndATapOpensItsEditor() {
        var state by mutableStateOf(UiFixtures.editableTranscript())
        val corrected = mutableListOf<Int>()
        show {
            TranscriptScreen(
                state,
                onBack = {},
                edits = TranscriptEditActions(onEditMode = { state = state.copy(editMode = it) }, onCorrect = { corrected += it }),
            )
        }
        compose.onNodeWithText(TranscriptRules.EDIT).performScrollTo().performClick()
        compose.onNodeWithText(TranscriptRules.EDIT_HINT).assertIsDisplayed()
        compose.onNodeWithText(TranscriptRules.EDIT_DONE).assertIsDisplayed()
        // Every line is a button named for who said it and when.
        val label = TranscriptRules.editLabel(state.turns[0])
        compose.onNodeWithContentDescription(label, substring = true).performScrollTo().performClick()
        compose.onNodeWithContentDescription(TranscriptRules.editLabel(state.turns[3]), substring = true).performScrollTo().performClick()
        assertEquals(listOf(0, 3), corrected)
        compose.onNodeWithText(TranscriptRules.EDIT_DONE).performScrollTo().performClick()
        compose.onNodeWithText(TranscriptRules.EDIT_HINT).assertDoesNotExist()
    }

    @Test
    fun withoutEditTalkBackStillOffersCorrect() {
        val corrected = mutableListOf<Int>()
        show { TranscriptScreen(UiFixtures.editableTranscript(), onBack = {}, edits = TranscriptEditActions(onCorrect = { corrected += it })) }
        val label = TranscriptRules.editLabel(UiFixtures.editableTranscript().turns[2])
        val node = compose.onAllNodes(
            SemanticsMatcher("has the $label action") { n ->
                n.config.getOrElseNullable(SemanticsActions.CustomActions) { null }.orEmpty().any { it.label == label }
            },
        ).onFirst()
        node.performScrollTo()
        val action = node.fetchSemanticsNode().config[SemanticsActions.CustomActions].first { it.label == label }
        compose.runOnIdle { action.action() }
        assertEquals(listOf(2), corrected)
    }

    @Test
    fun updateSummaryAndWhileItIsBeingMade() {
        var state by mutableStateOf(UiFixtures.editableTranscript())
        var asked = 0
        show { TranscriptScreen(state, onBack = {}, edits = TranscriptEditActions(onUpdateSummary = { asked++ })) }
        compose.onNodeWithText(TranscriptRules.UPDATE_SUMMARY).performScrollTo().performClick()
        assertEquals(1, asked)
        state = UiFixtures.editableTranscript(edited = true)
        compose.waitForIdle()
        compose.onNodeWithText(TranscriptRules.UPDATING_SUMMARY).assertIsDisplayed()
        // Not again while one is made; the line before stays meanwhile, with no Copy of it.
        compose.onNodeWithText(TranscriptRules.UPDATE_SUMMARY).assertDoesNotExist()
        compose.onNodeWithText(TranscriptRules.COPY).assertDoesNotExist()
        compose.onNodeWithText("Tandartspraktijk De Linden, goedemiddag.").performScrollTo().assertIsDisplayed()
        // The answer had no summary yet and none was shown before: the card still says it's coming.
        state = state.copy(summary = null)
        compose.waitForIdle()
        compose.onNodeWithText(TranscriptRules.UPDATING_SUMMARY).assertIsDisplayed()
        // A failed refresh leaves the edit intact and can be requested again without another edit.
        state = state.copy(summaryUpdating = false)
        compose.onNodeWithText(TranscriptRules.UPDATE_SUMMARY).performScrollTo().performClick()
        assertEquals(2, asked)
    }

    @Test
    fun theCallersNameIsOfferedOnlyInEditAndOnlyOnATap() {
        var state by mutableStateOf(UiFixtures.editableTranscript(addCaller = "Anna de Vries"))
        var added = 0
        show { TranscriptScreen(state, onBack = {}, edits = TranscriptEditActions(onEditMode = { state = state.copy(editMode = it) }, onAddCaller = { added++ })) }
        compose.onNodeWithText(VocabularyRules.addCaller("Anna de Vries")).assertDoesNotExist()
        compose.onNodeWithText(TranscriptRules.EDIT).performScrollTo().performClick()
        compose.onNodeWithText(VocabularyRules.ADD_CALLER_LINE).assertIsDisplayed()
        compose.onNodeWithText(VocabularyRules.addCaller("Anna de Vries")).performClick()
        assertEquals(1, added)
        state = state.copy(addingCaller = true)
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Adding").assertExists()
    }

    @Test
    fun theEditorSendsTheWordsAndAnOptionalSpelling() {
        val saved = mutableListOf<Pair<String, String?>>()
        var error by mutableStateOf<String?>(null)
        val turn = UiFixtures.editableTranscript().turns[0]
        show { TranscriptEditDialog(turn, sending = false, error = error, onCancel = {}, onSave = { t, r -> saved += t to r }) }
        compose.onNodeWithText(TranscriptRules.EDIT_TITLE).assertIsDisplayed()
        compose.onNodeWithText("${turn.name} · ${turn.time}").assertIsDisplayed()
        // Unchanged: nothing to save.
        compose.onNodeWithText(TranscriptRules.SAVE).assertIsNotEnabled()
        compose.onNode(hasSetTextAction() and hasText(first)).assertIsDisplayed()
        val field = compose.onNode(hasSetTextAction() and hasText(TranscriptRules.EDIT_FIELD))
        field.performTextClearance()
        field.performTextInput("Tandartspraktijk De Linden, goedemiddag.")
        compose.onNodeWithText(TranscriptRules.SAVE).assertIsEnabled()
        // Remember is off until Alex turns it on; on, it suggests the words that changed.
        val remember = compose.onNode(isToggleable() and hasText(TranscriptRules.REMEMBER, substring = true))
        remember.assertIsOff()
        remember.performClick()
        remember.assertIsOn()
        compose.onNode(hasSetTextAction() and hasText("Linden")).assertIsDisplayed()
        // Kept to the name.
        compose.onNode(hasSetTextAction() and hasText(TranscriptRules.REMEMBER_FIELD)).let {
            it.performTextClearance()
            it.performTextInput("De Linden")
        }
        compose.onNodeWithText(TranscriptRules.SAVE).performClick()
        assertEquals(listOf("Tandartspraktijk De Linden, goedemiddag." to "De Linden"), saved)
        // Off again: no spelling is sent.
        remember.performClick()
        compose.onNodeWithText(TranscriptRules.SAVE).performClick()
        assertEquals("Tandartspraktijk De Linden, goedemiddag." to null, saved.last())
        // Link's refusal shows in the editor.
        error = TranscriptRules.CHANGED_ELSEWHERE
        compose.waitForIdle()
        compose.onNodeWithText(TranscriptRules.CHANGED_ELSEWHERE).assertIsDisplayed()
    }

    @Test
    fun aSentenceIsNotASpelling() {
        val saved = mutableListOf<Pair<String, String?>>()
        val turn = UiFixtures.editableTranscript().turns[1]
        show { TranscriptEditDialog(turn, sending = false, error = null, onCancel = {}, onSave = { t, r -> saved += t to r }) }
        compose.onNode(isToggleable() and hasText(TranscriptRules.REMEMBER, substring = true)).performClick()
        compose.onNode(hasSetTextAction() and hasText(TranscriptRules.REMEMBER_FIELD)).performTextInput("Goedemiddag met Alex ik wil mijn afspraak verzetten")
        compose.onNodeWithText(VocabularyRules.NOT_A_SENTENCE).assertIsDisplayed()
        compose.onNodeWithText(TranscriptRules.SAVE).assertIsNotEnabled()
        assertTrue(saved.isEmpty())
    }

    @Test
    fun whileSendingNothingCanBeTyped() {
        show { TranscriptEditDialog(UiFixtures.editableTranscript().turns[0], sending = true, error = null, onCancel = {}, onSave = { _, _ -> }) }
        compose.onNodeWithText("Saving…").assertIsNotEnabled()
        compose.onNodeWithText(TranscriptRules.CANCEL).assertIsNotEnabled()
        compose.onNode(hasText(TranscriptRules.EDIT_FIELD)).assertIsNotEnabled()
    }

    @Test
    fun theVocabularyPageAddsAndRemoves() {
        val added = mutableListOf<String>()
        val removed = mutableListOf<String>()
        var state by mutableStateOf(VocabularyView(VocabularyView.Phase.READY, Vocabulary(1, listOf("De Linden", "Ouderkerk"))))
        show { VocabularyPage(state, onBack = {}, onAdd = { added += it }, onRemove = { removed += it }, onRetry = {}) }
        compose.onNodeWithText(VocabularyRules.count(2)).assertIsDisplayed()
        compose.onNodeWithText(VocabularyRules.ADD).assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextInput("Bram Visser")
        compose.onNodeWithText(VocabularyRules.ADD).performClick()
        assertEquals(listOf("Bram Visser"), added)
        compose.onNodeWithContentDescription(VocabularyRules.removeLabel("Ouderkerk")).performClick()
        assertEquals(listOf("Ouderkerk"), removed)
        // Too long is said as typed.
        compose.onNode(hasSetTextAction()).performTextInput("x".repeat(81))
        compose.onNodeWithText(VocabularyRules.TOO_LONG).assertIsDisplayed()
        compose.onNodeWithText(VocabularyRules.ADD).assertIsNotEnabled()
        // Away from home: no list.
        state = VocabularyView(VocabularyView.Phase.AWAY)
        compose.waitForIdle()
        compose.onNodeWithText(VocabularyRules.HOME_ONLY).assertIsDisplayed()
        compose.onAllNodesWithText("De Linden").fetchSemanticsNodes().let { assertTrue(it.isEmpty()) }
        // Empty.
        state = VocabularyView(VocabularyView.Phase.READY, Vocabulary(0, emptyList()))
        compose.waitForIdle()
        compose.onNodeWithText(VocabularyRules.EMPTY_LIST).assertIsDisplayed()
    }

    @Test
    fun theVocabularyRowOpensItsPage() {
        var opened = 0
        show { TranscriptsPage(UiFixtures.quietHours(UiFixtures.SETTINGS_SCHEDULED), onChange = {}, onBack = {}, onVocabulary = { opened++ }) }
        compose.onNodeWithText(VocabularyRules.ROW).performScrollTo().performClick()
        assertEquals(1, opened)
        compose.onNodeWithText(VocabularyRules.ROW_LINE).assertIsDisplayed()
    }
}
