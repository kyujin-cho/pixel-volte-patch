package dev.bluehouse.enablevolte.pages

import android.telephony.CarrierConfigManager
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.bluehouse.enablevolte.R
import dev.bluehouse.enablevolte.SubscriptionModer
import dev.bluehouse.enablevolte.components.ClickablePropertyView
import dev.bluehouse.enablevolte.components.FiniteLoadingDialog
import dev.bluehouse.enablevolte.components.InfiniteLoadingDialog
import dev.bluehouse.enablevolte.components.ValueType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.lang.reflect.Field

// Editable CarrierConfig keys whose constant name lacks a type suffix. Used only when
// the current value is absent and its type cannot be derived from the value itself.
val UNSUFFIXED_KEY_VALUE_TYPES =
    mapOf(
        "KEY_AUTO_CANCEL_CS_REJECT_NOTIFICATION" to ValueType.Bool,
        "KEY_AUTO_RETRY_FAILED_WIFI_EMERGENCY_CALL" to ValueType.Bool,
        "KEY_CONFIG_WIFI_DISABLE_IN_ECBM" to ValueType.Bool,
        "KEY_GSM_CDMA_CALLS_CAN_BE_HD_AUDIO" to ValueType.Bool,
        "KEY_HIDE_ENABLE_2G" to ValueType.Bool,
        "KEY_IGNORE_DATA_ENABLED_CHANGED_FOR_VIDEO_CALLS" to ValueType.Bool,
        "KEY_VIDEO_CALLS_CAN_BE_HD_AUDIO" to ValueType.Bool,
        "KEY_WIFI_CALLS_CAN_BE_HD_AUDIO" to ValueType.Bool,
        "KEY_WFC_SPN_USE_ROOT_LOCALE" to ValueType.Bool,
        "KEY_HOTSPOT_MAX_CLIENT_COUNT" to ValueType.Int,
        "KEY_UNDELIVERED_SMS_MESSAGE_EXPIRATION_TIME" to ValueType.Long,
        "KEY_CARRIER_DEFAULT_ACTIONS_ON_RESET" to ValueType.StringArray,
        "KEY_CARRIER_DEFAULT_ACTIONS_ON_DEFAULT_NETWORK_AVAILABLE" to ValueType.StringArray,
        "KEY_RATCHET_RAT_FAMILIES" to ValueType.StringArray,
        "KEY_SUGGESTION_SSID_LIST_WITH_MAC_RANDOMIZATION_DISABLED" to ValueType.StringArray,
    )

fun getValueTypeFromValue(value: Any?): ValueType =
    when (value) {
        is Boolean -> ValueType.Bool
        is Int -> ValueType.Int
        is Long -> ValueType.Long
        is String -> ValueType.String
        is IntArray -> ValueType.IntArray
        is LongArray -> ValueType.LongArray
        is BooleanArray -> ValueType.BoolArray
        is Array<*> -> if (value.isArrayOf<String>()) ValueType.StringArray else ValueType.Unknown
        else -> ValueType.Unknown
    }

fun getValueTypeFromFieldName(key: String): ValueType {
    val split = key.split("_")
    return when (split.last()) {
        "BOOL", "BOOLEAN" -> ValueType.Bool
        "STRING" -> ValueType.String
        "STRINGS" -> ValueType.StringArray
        "INT" -> ValueType.Int
        "LONG" -> ValueType.Long
        "ARRAY" -> {
            when (split[split.size - 2]) {
                "INT" -> ValueType.IntArray
                "BOOL", "BOOLEAN" -> ValueType.BoolArray
                "STRING" -> ValueType.StringArray
                "LONG" -> ValueType.LongArray
                else -> ValueType.Unknown
            }
        }
        else -> ValueType.Unknown
    }
}

fun ValueType.elementType(): ValueType =
    when (this) {
        ValueType.IntArray -> ValueType.Int
        ValueType.LongArray -> ValueType.Long
        ValueType.BoolArray -> ValueType.Bool
        ValueType.StringArray -> ValueType.String
        else -> this
    }

fun parseTypedValue(
    fieldType: ValueType,
    value: String?,
): Any? =
    when (fieldType) {
        ValueType.Int, ValueType.IntArray -> value?.toIntOrNull()
        ValueType.Long, ValueType.LongArray -> value?.toLongOrNull()
        ValueType.Bool, ValueType.BoolArray -> value?.let { it == "true" }
        ValueType.String, ValueType.StringArray -> value
        else -> null
    }

fun isValidTypedInput(
    fieldType: ValueType,
    value: String?,
): Boolean = parseTypedValue(fieldType, value) != null

/**
 * An untouched array item. For String arrays only null counts, so existing empty or
 * whitespace-only strings in the carrier config are kept.
 */
fun isBlankArrayItem(
    elementType: ValueType,
    value: String?,
): Boolean = if (elementType == ValueType.String) value == null else value.isNullOrBlank()

/**
 * Parses array editor items for saving. Blank items (e.g. freshly added with "+") are dropped.
 * Returns null when any non-blank item does not parse for [elementType].
 */
fun parseArrayItemsForSave(
    elementType: ValueType,
    items: List<String?>,
): List<Any>? =
    items
        .filterNot { isBlankArrayItem(elementType, it) }
        .map { parseTypedValue(elementType, it) ?: return null }

fun BaseDataRow.isSavable(): Boolean =
    when (this) {
        is DataRow -> isValidTypedInput(fieldType, value)
        is ListDataRow -> parseArrayItemsForSave(fieldType, value) != null
        else -> false
    }

abstract class BaseDataRow(
    open val field: Field,
    open val rawValue: Any?,
    open val valueType: ValueType,
) {
    val key: String get() {
        return try {
            this.field.get(this.field) as String
        } catch (e: NullPointerException) {
            "(unknown)"
        }
    }
    val fieldName: String get() = this.field.name

    open val fieldType: ValueType get() = valueType
    abstract val typedValue: Any?
}

data class DataRow(
    override val field: Field,
    override val rawValue: Any?,
    override val valueType: ValueType = getValueTypeFromFieldName(field.name),
) : BaseDataRow(field, rawValue, valueType) {
    val value: String? get() = this.rawValue?.toString()

    override fun toString(): String = this.value ?: "(null)"

    override val typedValue: Any? get() = parseTypedValue(fieldType, this.value)
}

data class ListDataRow(
    override val field: Field,
    override val rawValue: List<Any?>,
    override val valueType: ValueType = getValueTypeFromFieldName(field.name),
) : BaseDataRow(field, rawValue, valueType) {
    val value: List<String?> get() = this.rawValue.map { it?.toString() }

    override fun toString(): String = "[" + this.value.joinToString(",") + "]"

    override val fieldType: ValueType get() =
        when (super.fieldType) {
            ValueType.IntArray -> ValueType.Int
            ValueType.LongArray -> ValueType.Long
            ValueType.BoolArray -> ValueType.Bool
            ValueType.StringArray -> ValueType.String
            else -> ValueType.Unknown
        }
    override val typedValue: List<Any?> get() = this.value.map { parseTypedValue(fieldType, it) }
}

fun <T> List<T>.replaceAt(
    index: Int,
    newItem: T,
): List<T> = this.subList(0, index) + listOf(newItem) + this.subList(index + 1, this.size)

fun <T> List<T>.append(newItem: T): List<T> = this + listOf(newItem)

fun <T> List<T>.removeAt(index: Int): List<T> = this.subList(0, index) + this.subList(index + 1, this.size)

@Suppress("ktlint:standard:function-naming")
@Composable
fun SingleValueEditor(
    data: DataRow,
    allowBlank: Boolean = false,
    onValueChange: (String) -> Unit,
) {
    val elementType = data.fieldType.elementType()
    when (elementType) {
        ValueType.Bool -> {
            val typedValue = data.typedValue == true
            Row(
                modifier = Modifier.selectableGroup().fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = typedValue,
                    onClick = { onValueChange("true") },
                )
                Text(stringResource(R.string.true_))
                RadioButton(
                    selected = !typedValue,
                    onClick = { onValueChange("false") },
                )
                Text(stringResource(R.string.false_))
            }
        }
        ValueType.Int, ValueType.Long -> {
            val isError = !(allowBlank && isBlankArrayItem(elementType, data.value)) && !isValidTypedInput(elementType, data.value)
            TextField(
                value = data.value ?: "",
                onValueChange = { onValueChange(it) },
                isError = isError,
                supportingText =
                    if (isError) {
                        { Text(stringResource(R.string.invalid_number_value, elementType.name)) }
                    } else {
                        null
                    },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        ValueType.String ->
            TextField(
                value = data.value ?: "",
                onValueChange = { onValueChange(it) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                modifier = Modifier.fillMaxWidth(),
            )
        else -> {}
    }
}

@Suppress("ktlint:standard:function-naming")
@Composable
fun MultiValueEditor(
    _data: ListDataRow,
    onUpdate: (List<String?>) -> Unit,
) {
    val scrollState = rememberScrollState()
    var data by remember { mutableStateOf(_data) }
    var editIndex by remember { mutableIntStateOf(-1) }
    var valueBeforeEdit by remember { mutableStateOf<String?>(null) }
    val items by remember(data.value) { derivedStateOf { data.value } }
    LaunchedEffect(items) {
        scrollState.scrollTo(scrollState.maxValue)
    }

    // Propagate every change so the dialog's Confirm button always validates what is on screen.
    fun applyItems(newItems: List<String?>) {
        data = data.copy(rawValue = newItems)
        onUpdate(newItems)
    }

    Column {
        Column(modifier = Modifier.height(150.dp).verticalScroll(scrollState)) {
            items.mapIndexed { index, it ->
                val itemValid = isBlankArrayItem(data.fieldType, it) || isValidTypedInput(data.fieldType, it)
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("${index + 1}: ")
                    if (index == editIndex) {
                        Box(modifier = Modifier.weight(1f)) {
                            SingleValueEditor(
                                DataRow(field = data.field, rawValue = it, valueType = data.fieldType),
                                allowBlank = true,
                            ) { updated ->
                                applyItems(items.replaceAt(index, updated))
                            }
                        }
                        IconButton(onClick = {
                            applyItems(items.replaceAt(index, valueBeforeEdit))
                            editIndex = -1
                        }) { Icon(imageVector = Icons.Filled.Close, contentDescription = "") }
                        IconButton(
                            enabled = itemValid,
                            onClick = { editIndex = -1 },
                        ) { Icon(imageVector = Icons.Filled.CheckCircle, contentDescription = "") }
                    } else {
                        Text(
                            it.toString(),
                            fontSize = 18.sp,
                            fontFamily = FontFamily.Monospace,
                            color = if (itemValid) Color.Unspecified else MaterialTheme.colorScheme.error,
                            modifier = Modifier.weight(1f, fill = true),
                        )
                        IconButton(onClick = {
                            valueBeforeEdit = it
                            editIndex = index
                        }) { Icon(imageVector = Icons.Filled.Edit, contentDescription = "") }
                        IconButton(onClick = {
                            applyItems(items.removeAt(index))
                            if (editIndex > index) editIndex -= 1
                        }) { Icon(imageVector = Icons.Filled.Delete, contentDescription = "") }
                    }
                }
                Divider()
            }
        }
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(modifier = Modifier.weight(1f, fill = true))
            IconButton(onClick = {
                // A Bool item is shown with "false" selected, so store that instead of null.
                applyItems(items.append(if (data.fieldType == ValueType.Bool) "false" else null))
            }) { Icon(imageVector = Icons.Filled.Add, contentDescription = "") }
        }
    }
}

data class Section(
    val name: String,
    val rows: List<BaseDataRow>,
)

fun fieldToDataRow(
    moder: SubscriptionModer,
    field: Field,
): BaseDataRow {
    try {
        val value = field.get(field) as String
        return when (getValueTypeFromFieldName(field.name)) {
            ValueType.Int -> DataRow(field, moder.getIntValue(value))
            ValueType.String -> DataRow(field, moder.getStringValue(value))
            ValueType.Bool ->
                DataRow(
                    field,
                    moder.getBooleanValue(value),
                )
            ValueType.Long -> DataRow(field, moder.getLongValue(value))
            ValueType.IntArray ->
                ListDataRow(
                    field,
                    moder.getIntArrayValue(value).toList(),
                )
            ValueType.BoolArray ->
                ListDataRow(
                    field,
                    moder.getBooleanArrayValue(value).toList(),
                )
            ValueType.StringArray ->
                ListDataRow(
                    field,
                    moder.getStringArrayValue(value).toList(),
                )
            ValueType.LongArray ->
                ListDataRow(
                    field,
                    moder.getLongArrayValue(value).toList(),
                )
            ValueType.Unknown -> {
                val anyVal = moder.getValue(value)
                val type =
                    if (anyVal == null) {
                        UNSUFFIXED_KEY_VALUE_TYPES[field.name] ?: ValueType.Unknown
                    } else {
                        getValueTypeFromValue(anyVal)
                    }
                when (type) {
                    ValueType.IntArray -> ListDataRow(field, (anyVal as? IntArray)?.toList().orEmpty(), type)
                    ValueType.LongArray -> ListDataRow(field, (anyVal as? LongArray)?.toList().orEmpty(), type)
                    ValueType.BoolArray -> ListDataRow(field, (anyVal as? BooleanArray)?.toList().orEmpty(), type)
                    ValueType.StringArray -> ListDataRow(field, (anyVal as? Array<*>)?.toList().orEmpty(), type)
                    else -> DataRow(field, anyVal, type)
                }
            }
        }
    } catch (e: NullPointerException) {
        return DataRow(field, null)
    } catch (e: IllegalStateException) {
        // The telephony service went away (e.g. com.android.phone restarting).
        return DataRow(field, null)
    }
}

@Suppress("ktlint:standard:function-naming")
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Editor(subId: Int) {
    val TAG = "HomeActivity:Editor"
    val context = LocalContext.current
    var sections by remember { mutableStateOf(listOf<Section>()) }
    var loading by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var dataToEdit by remember { mutableStateOf<BaseDataRow?>(null) }
    var sectionIndexOfEditingData by remember { mutableIntStateOf(-1) }
    var rowIndexOfEditingData by remember { mutableIntStateOf(-1) }
    var rowsLoaded by remember { mutableIntStateOf(0) }
    var rowsToLoad by remember { mutableIntStateOf(1) }
    var searchKeyword by remember { mutableStateOf("") }
    var showFieldNameInsteadOfKey by remember { mutableStateOf(false) }
    val filteredSections =
        remember(sections, searchKeyword) {
            if (searchKeyword.isEmpty()) {
                sections
            } else {
                sections.map { it ->
                    Section(
                        name = it.name,
                        rows =
                            it.rows
                                .filter { row ->
                                    row.key.contains(searchKeyword) ||
                                        row.fieldName.contains(searchKeyword)
                                }.map { ii -> ii },
                    )
                }
            }
        }

    val moder = SubscriptionModer(context, subId)

    LaunchedEffect(true) {
        withContext(Dispatchers.Default) {
            val classes =
                listOf(
                    CarrierConfigManager::class.java,
                    *CarrierConfigManager::class.java.declaredClasses,
                )
            val fields =
                listOf(
                    CarrierConfigManager::class.java,
                    *CarrierConfigManager::class.java.declaredClasses,
                ).map {
                    it.declaredFields.filter { field ->
                        field.name != "KEY_PREFIX" &&
                            field.name.startsWith(
                                "KEY_",
                            )
                    }
                }.flatten()
            rowsToLoad = fields.size
            sections =
                classes.map { cls ->
                    Section(
                        name = cls.simpleName,
                        rows =
                            cls.declaredFields.filter { field -> field.name != "KEY_PREFIX" && field.name.startsWith("KEY_") }.map {
                                rowsLoaded += 1
                                fieldToDataRow(moder, it)
                            },
                    )
                }
            loading = false
        }
    }

    if (loading) {
        FiniteLoadingDialog(current = rowsLoaded, total = rowsToLoad)
        return
    }
    if (saving) {
        InfiniteLoadingDialog()
        return
    }

    LazyColumn {
        stickyHeader {
            Row(
                modifier = Modifier.background(MaterialTheme.colorScheme.primaryContainer),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton({ showFieldNameInsteadOfKey = !showFieldNameInsteadOfKey }) {
                    if (showFieldNameInsteadOfKey) {
                        Text("a")
                    } else {
                        Text("A")
                    }
                }
                TextField(
                    searchKeyword,
                    modifier =
                        Modifier.fillMaxWidth().weight(
                            1f,
                        ),
                    label = { Text(stringResource(R.string.search)) },
                    onValueChange = {
                        searchKeyword =
                            it
                    },
                    singleLine = true,
                    trailingIcon = {
                        if (searchKeyword.isNotEmpty()) {
                            IconButton({ searchKeyword = "" }) {
                                Icon(Icons.Filled.Clear, contentDescription = stringResource(R.string.clear_search))
                            }
                        }
                    },
                )
            }
        }
        filteredSections.forEachIndexed { sectionIndex, section ->
            item {
                Box(
                    modifier =
                        Modifier
                            .background(MaterialTheme.colorScheme.secondaryContainer)
                            .fillMaxWidth(),
                ) {
                    Text(section.name, modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 4.dp))
                }
            }
            items(section.rows) { row ->
                Surface(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                ) {
                    ClickablePropertyView(
                        label =
                            if (showFieldNameInsteadOfKey) {
                                row.fieldName
                            } else {
                                row.key
                            },
                        value = row.toString(),
                        labelFontFamily = FontFamily.Monospace,
                        onClick =
                            if (row.fieldType != ValueType.Unknown) {
                                {
                                    sectionIndexOfEditingData = sectionIndex
                                    rowIndexOfEditingData = sections[sectionIndex].rows.indexOf(row)
                                    dataToEdit = row
                                }
                            } else {
                                null
                            },
                    )
                }
            }
        }
    }

    fun updateRow(data: BaseDataRow) {
        if (data.rawValue == null) return
        try {
            when (data) {
                is DataRow -> {
                    val typedValue = data.typedValue ?: return
                    when (data.fieldType) {
                        ValueType.Int -> moder.updateCarrierConfig(data.key, typedValue as Int)
                        ValueType.Long -> moder.updateCarrierConfig(data.key, typedValue as Long)
                        ValueType.Bool -> moder.updateCarrierConfig(data.key, typedValue as Boolean)
                        ValueType.String -> moder.updateCarrierConfig(data.key, typedValue as String)
                        else -> {}
                    }
                }
                is ListDataRow -> {
                    val typedValues = parseArrayItemsForSave(data.fieldType, data.value) ?: return
                    when (data.fieldType) {
                        ValueType.Int -> moder.updateCarrierConfig(data.key, typedValues.map { it as Int }.toIntArray())
                        ValueType.Long -> moder.updateCarrierConfig(data.key, typedValues.map { it as Long }.toLongArray())
                        ValueType.Bool -> moder.updateCarrierConfig(data.key, typedValues.map { it as Boolean }.toBooleanArray())
                        ValueType.String -> moder.updateCarrierConfig(data.key, typedValues.map { it as String }.toTypedArray())
                        else -> {}
                    }
                }
            }
            val updatedData = fieldToDataRow(moder, data.field)
            val newRows = sections[sectionIndexOfEditingData].rows.replaceAt(rowIndexOfEditingData, updatedData)
            val newSections = sections.replaceAt(sectionIndexOfEditingData, sections[sectionIndexOfEditingData].copy(rows = newRows))
            sections = newSections
        } catch (e: Exception) {
            Log.e(TAG, "Failed to update ${data.key}", e)
            Toast
                .makeText(
                    context,
                    context.getString(R.string.update_value_failed, e.message ?: e.javaClass.simpleName),
                    Toast.LENGTH_LONG,
                ).show()
        }
    }

    @Composable
    fun renderEditDialog(data: BaseDataRow) {
        Dialog(
            onDismissRequest = { dataToEdit = null },
            properties = DialogProperties(),
        ) {
            Card(
                colors =
                    CardDefaults.cardColors(
                        containerColor = AlertDialogDefaults.containerColor,
                        contentColor = AlertDialogDefaults.textContentColor,
                    ),
            ) {
                Column {
                    Row(modifier = Modifier.padding(16.dp)) {
                        Column {
                            Text(stringResource(R.string.edit_value), fontWeight = FontWeight.Medium, fontSize = 24.sp)
                            Text(
                                "${data.key} (${data.fieldName})",
                                modifier = Modifier.padding(top = 6.dp),
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                    Row(modifier = Modifier.padding(8.dp).fillMaxWidth()) {
                        when (data) {
                            is DataRow -> SingleValueEditor(data) { dataToEdit = data.copy(rawValue = it) }
                            is ListDataRow ->
                                MultiValueEditor(data) {
                                    dataToEdit = data.copy(rawValue = it)
                                }
                            else -> Box(modifier = Modifier.fillMaxWidth())
                        }
                    }
                    Row(modifier = Modifier.align(Alignment.End).padding(top = 16.dp)) {
                        TextButton(
                            border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.primary),
                            modifier = Modifier.padding(end = 8.dp),
                            shape = ButtonDefaults.outlinedShape,
                            onClick = { dataToEdit = null },
                        ) { Text(stringResource(R.string.dismiss)) }
                        TextButton(
                            border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.primary),
                            shape = ButtonDefaults.outlinedShape,
                            colors =
                                ButtonDefaults.filledTonalButtonColors(
                                    containerColor = MaterialTheme.colorScheme.primary,
                                ),
                            enabled = data.isSavable(),
                            onClick = {
                                dataToEdit = null
                                saving = true
                                updateRow(data)
                                saving = false
                            },
                        ) { Text(stringResource(R.string.confirm)) }
                    }
                }
            }
        }
    }

    dataToEdit?.let { data ->
        renderEditDialog(data)
    }
}
