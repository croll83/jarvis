package com.jarvis.voice.mobile.glasses.nav.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jarvis.voice.mobile.glasses.nav.NavFavoriteType
import com.jarvis.voice.mobile.ui.AppNavigator
import com.jarvis.voice.mobile.ui.JarvisColors

/** Foglio dal basso per il nome e l'icona di un preferito, nuovo o già salvato. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun FavoriteEditor(model: NavSearchModel, nav: AppNavigator) {
    val d = model.draft ?: return
    fun save(replace: Boolean) {
        if (d.name.isBlank()) return
        if (model.saveDraft(replace) && d.closesSearch) nav.back()
    }
    ModalBottomSheet(
        onDismissRequest = { model.draft = null },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = JarvisColors.bgMid,
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
            Text(
                if (d.isNew) "Nuovo preferito" else "Modifica preferito",
                color = JarvisColors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 20.sp, modifier = Modifier.semantics { heading() },
            )
            if (d.base.address.isNotEmpty()) Note(d.base.address)
            if (d.note.isNotEmpty()) Note(d.note)
            OutlinedTextField(
                value = d.name,
                onValueChange = { model.draft = d.named(it) },
                label = { Text("Nome") },
                supportingText = {
                    Text(
                        when {
                            d.duplicate != null -> "Hai già un preferito con questo nome"
                            d.failed -> "Non sono riuscito a salvarlo, riprova"
                            else -> "È il nome da dire a Jarvis, per esempio \"portami a ${d.name.trim().ifEmpty { "casa" }}\""
                        },
                    )
                },
                isError = d.duplicate != null || d.failed,
                singleLine = true,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { save(replace = false) }),
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            )
            Text("Icona", color = JarvisColors.textPrimary, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 12.dp, bottom = 6.dp))
            FlowRow(
                Modifier.selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NavFavoriteType.entries.forEach { t -> TypeChip(t, d.type == t) { model.draft = d.copy(type = t, typeChosen = true) } }
            }
            Spacer(Modifier.height(16.dp))
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { model.draft = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Annulla") }
                if (d.duplicate != null) {
                    Button(onClick = { save(replace = true) }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Sostituisci") }
                } else {
                    Button(onClick = { save(replace = false) }, enabled = d.name.isNotBlank(), modifier = Modifier.heightIn(min = 48.dp)) { Text("Salva") }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun TypeChip(type: NavFavoriteType, selected: Boolean, onSelect: () -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    Row(
        Modifier.heightIn(min = 48.dp).clip(shape)
            .background(if (selected) type.color().copy(alpha = 0.18f) else JarvisColors.panel)
            .border(if (selected) 2.dp else 1.dp, if (selected) type.color() else JarvisColors.panelBorder, shape)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(painterResource(type.icon()), contentDescription = null, tint = type.color(), modifier = Modifier.size(20.dp))
        Text(type.label, color = JarvisColors.textPrimary, fontSize = 14.sp)
    }
}
