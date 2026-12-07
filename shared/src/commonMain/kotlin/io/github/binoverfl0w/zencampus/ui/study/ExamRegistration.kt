package io.github.binoverfl0w.zencampus.ui.study

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.binoverfl0w.zencampus.data.studis.StudisExamOption
import io.github.binoverfl0w.zencampus.data.studis.StudisRegistrationResult
import io.github.binoverfl0w.zencampus.data.studis.StudisRegistrationStatus
import io.github.binoverfl0w.zencampus.model.CampusException
import io.github.binoverfl0w.zencampus.model.FailureKind
import io.github.binoverfl0w.zencampus.model.StudisOfferedExam
import io.github.binoverfl0w.zencampus.ui.design.*
import io.github.binoverfl0w.zencampus.ui.exam
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private sealed interface RegistrationStep {
    data object Loading : RegistrationStep
    data class Choose(val options: List<StudisExamOption>) : RegistrationStep
    data object Sending : RegistrationStep
    data class Done(val result: StudisRegistrationResult) : RegistrationStep
    data class Failed(val kind: FailureKind) : RegistrationStep
}

/**
 * Registers for one offered exam: reads STUDIS' offer for the module, shows exactly what will be sent (exam, date,
 * examiner, module group, the withdrawal deadline) and sends it once after the student confirms. The result is
 * STUDIS' own answer; an unclear answer sends the student to STUDIS instead of trying again.
 */
@Composable
internal fun ExamRegistrationDialog(
    exam: StudisOfferedExam,
    /** When the opposite step closes: withdrawal when registering, registration again when withdrawing. */
    deadline: String?,
    /** Withdraw from a registered exam instead of registering. */
    withdraw: Boolean,
    loadOptions: suspend (String) -> List<StudisExamOption>,
    register: suspend (StudisExamOption) -> StudisRegistrationResult,
    onOpenStudis: () -> Unit, onDismiss: () -> Unit,
) {
    val words = LocalWords.current
    val scope = rememberCoroutineScope()
    var step by remember(exam) { mutableStateOf<RegistrationStep>(RegistrationStep.Loading) }
    var chosen by remember(exam) { mutableStateOf<StudisExamOption?>(null) }
    LaunchedEffect(exam) {
        val code = exam.code ?: run { step = RegistrationStep.Choose(emptyList()); return@LaunchedEffect }
        step = try {
            val options = loadOptions(code).filter { if (withdraw) it.withdraws else it.registers }
            chosen = options.singleOrNull()
            RegistrationStep.Choose(options)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { RegistrationStep.Failed((e as? CampusException)?.kind ?: FailureKind.OFFLINE) }
    }
    val sending = step == RegistrationStep.Sending
    ZenDialog(
        onDismissRequest = { if (!sending) onDismiss() },
        title = { Text(when (val current = step) {
            is RegistrationStep.Done -> words.exam(when (current.result.status) {
                StudisRegistrationStatus.SUCCESS -> if (withdraw) "withdrawn" else "success"
                StudisRegistrationStatus.DENIED -> if (withdraw) "withdraw_denied" else "denied"
                StudisRegistrationStatus.UNCERTAIN -> "uncertain"
            })
            else -> words.exam(if (withdraw) "withdraw_title" else "register_title")
        }) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()).testTag("exam-registration"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(exam.title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                when (val current = step) {
                    RegistrationStep.Loading -> { Text(words.exam("loading_offers")); LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    is RegistrationStep.Failed -> Text(words.failure(current.kind))
                    is RegistrationStep.Choose -> if (current.options.isEmpty()) Text(words.exam(if (withdraw) "no_withdraw" else "no_offers")) else {
                        if (current.options.size > 1) Text(words.exam("choose_group"))
                        current.options.forEach { option ->
                            Row(Modifier.fillMaxWidth().selectable(chosen == option, role = Role.RadioButton) { chosen = option },
                                verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (current.options.size > 1) RadioButton(chosen == option, onClick = null)
                                OptionFacts(option)
                            }
                        }
                        Text(if (withdraw) deadline?.let { words.exam("withdraw_body").replace("%s", it) } ?: words.exam("withdraw_body_open")
                            else deadline?.let { words.exam("binding").replace("%s", it) } ?: words.exam("binding_open"))
                        SmallLabel(words.exam("send_once"))
                    }
                    RegistrationStep.Sending -> { Text(words.exam(if (withdraw) "withdrawing" else "sending")); LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    is RegistrationStep.Done -> {
                        when (current.result.status) {
                            StudisRegistrationStatus.SUCCESS -> Text(words.exam(if (withdraw) "withdrawn_body" else "success_body"))
                            StudisRegistrationStatus.DENIED -> {}
                            StudisRegistrationStatus.UNCERTAIN -> Text(words.exam("uncertain_body"))
                        }
                        current.result.message.takeIf { it.isNotBlank() }?.let { Text(words.exam("studis_says").replace("%s", it)) }
                    }
                }
            }
        },
        confirmButton = {
            when (val current = step) {
                is RegistrationStep.Choose -> if (current.options.isNotEmpty()) DialogButton(words.exam(if (withdraw) "withdraw" else "register"), {
                    // A second tap before the dialog redraws must not send again.
                    val option = chosen?.takeIf { step is RegistrationStep.Choose } ?: return@DialogButton
                    step = RegistrationStep.Sending
                    scope.launch {
                        step = try { RegistrationStep.Done(register(option)) }
                        catch (e: CancellationException) { throw e }
                        catch (e: Exception) {
                            // A failure before the submit (signed out, offline) sent nothing; after it, the provider
                            // already reports the answer as uncertain.
                            RegistrationStep.Failed((e as? CampusException)?.kind ?: FailureKind.OFFLINE)
                        }
                    }
                }, enabled = chosen != null, primary = true, destructive = withdraw) else DialogButton(words.exam("done"), onDismiss, primary = true)
                RegistrationStep.Loading, RegistrationStep.Sending ->
                    DialogButton(words.exam(if (withdraw) "withdraw" else "register"), {}, enabled = false, primary = true, destructive = withdraw)
                else -> DialogButton(words.exam("done"), onDismiss, primary = true)
            }
        },
        dismissButton = {
            if (step is RegistrationStep.Choose || step == RegistrationStep.Loading) DialogButton(words.exam("cancel"), onDismiss)
        },
        neutralButton = {
            val current = step
            if (current is RegistrationStep.Failed || current is RegistrationStep.Done && current.result.status != StudisRegistrationStatus.SUCCESS ||
                current is RegistrationStep.Choose && current.options.isEmpty())
                ZenLink(words.exam("open_studis"), onOpenStudis)
        },
    )
}

@Composable
private fun OptionFacts(option: StudisExamOption) {
    val words = LocalWords.current
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(option.session.removePrefix("Prüfung:").trim().ifBlank { option.title }, color = MaterialTheme.colorScheme.onSurface)
        if (option.parts.isNotEmpty()) SmallLabel(option.parts.joinToString(" · "))
        if (option.examiners.isNotEmpty()) SmallLabel("${words.exam("examiner")}: ${option.examiners.joinToString(", ")}")
        if (option.context.isNotBlank()) SmallLabel(option.context)
    }
}
