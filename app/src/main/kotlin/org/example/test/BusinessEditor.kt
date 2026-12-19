package org.example.test

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.time.LocalTime
import java.time.format.DateTimeParseException

/**
 * Local-first business listings (prototype): a business is a [Pin] with a category, hours, phone and notes.
 * Everything is stored on the phone (SharedPreferences, same as dropped pins). No accounts, no sharing, no server.
 * The category is one of the pin categories PinImages already draws, so a business shows as a normal category pin.
 */
val BUSINESS_CATEGORIES = listOf(
    "Food" to "food", "Shop" to "shop", "Lodging" to "lodging", "Health" to "health",
    "Education" to "school", "Services" to "civic", "Bar" to "bar", "Other" to "other",
)

fun businessCategoryLabel(cat: String): String = BUSINESS_CATEGORIES.firstOrNull { it.second == cat }?.first ?: ""

private fun parseTime(s: String): LocalTime? =
    try { LocalTime.parse(s.trim().padStart(5, '0')) } catch (e: DateTimeParseException) { null }

/** "Open now · closes 17:00", "Closed · opens 08:00", or "" when the business has no hours. Same hours every day. */
fun openStatus(pin: Pin, now: LocalTime = LocalTime.now()): String {
    val o = parseTime(pin.opens) ?: return ""
    val c = parseTime(pin.closes) ?: return ""
    val open = when {
        o == c -> true                       // same time = open 24 hours
        o < c -> now >= o && now < c
        else -> now >= o || now < c          // past midnight, e.g. 18:00-02:00
    }
    return if (open) "Open now · closes ${pin.closes.trim()}" else "Closed · opens ${pin.opens.trim()}"
}

@Composable
fun BusinessDialog(pin: Pin, onSave: (Pin) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(if (pin.title == "Dropped pin") "" else pin.title) }
    var cat by remember { mutableStateOf(pin.category) } // "" = plain dropped pin (red)
    var opens by remember { mutableStateOf(pin.opens) }
    var closes by remember { mutableStateOf(pin.closes) }
    var phone by remember { mutableStateOf(pin.phone) }
    var notes by remember { mutableStateOf(pin.notes) }
    var address by remember { mutableStateOf(pin.address) }
    val noHours = opens.isBlank() && closes.isBlank()
    val hoursOk = noHours || (parseTime(opens) != null && parseTime(closes) != null)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit pin") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth())
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    (listOf("Plain pin" to "") + BUSINESS_CATEGORIES).forEach { (label, key) ->
                        FilterChip(selected = cat == key, onClick = { cat = key }, label = { Text(label) })
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(opens, { opens = it }, label = { Text("Opens") }, placeholder = { Text("08:00") },
                        singleLine = true, isError = !hoursOk, modifier = Modifier.weight(1f))
                    OutlinedTextField(closes, { closes = it }, label = { Text("Closes") }, placeholder = { Text("17:00") },
                        singleLine = true, isError = !hoursOk, modifier = Modifier.weight(1f))
                }
                if (!hoursOk) Text("Use 24-hour times like 08:00 and 17:00, or leave both empty.")
                OutlinedTextField(address, { address = it }, label = { Text("Address (optional)") },
                    supportingText = { Text("Only used to double-check the outline's position") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(phone, { phone = it }, label = { Text("Phone") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth())
                OutlinedTextField(notes, { notes = it }, label = { Text("Services, menu or notes") },
                    minLines = 2, modifier = Modifier.fillMaxWidth())
                if (pin.building.isNotEmpty()) Text("Placed on a suggested building (${pin.building.take(8)}…)")
            }
        },
        confirmButton = {
            TextButton(enabled = name.isNotBlank() && hoursOk, onClick = {
                onSave(pin.copy(title = name.trim(), category = cat, opens = opens.trim(), closes = closes.trim(),
                    phone = phone.trim(), notes = notes.trim(), address = address.trim()))
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } },
    )
}
