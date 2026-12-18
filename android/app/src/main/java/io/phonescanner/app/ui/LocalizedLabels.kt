package io.phonescanner.app.ui

import android.content.Context
import io.phonescanner.app.R
import io.phonescanner.core.model.OutputMode
import io.phonescanner.core.model.OutputStatus
import io.phonescanner.core.model.TransportPriority

fun OutputMode.localizedLabel(context: Context): String = when (this) {
    OutputMode.AUTO -> context.getString(R.string.mode_auto)
    OutputMode.HID_ONLY -> context.getString(R.string.mode_hid_only)
    OutputMode.DATA_ONLY -> context.getString(R.string.mode_data_only)
    OutputMode.CLIPBOARD_ONLY -> context.getString(R.string.mode_clipboard_only)
}

fun TransportPriority.localizedLabel(context: Context): String = when (this) {
    TransportPriority.GATT_FIRST -> context.getString(R.string.priority_gatt_first)
    TransportPriority.HID_FIRST -> context.getString(R.string.priority_hid_first)
}

fun OutputStatus.localizedLabel(context: Context): String = when (this) {
    OutputStatus.DECODED -> context.getString(R.string.status_decoded)
    OutputStatus.PENDING -> context.getString(R.string.status_pending)
    OutputStatus.SENT_HID -> context.getString(R.string.status_sent_hid)
    OutputStatus.SENT_DATA -> context.getString(R.string.status_sent_data)
    OutputStatus.ACKNOWLEDGED -> context.getString(R.string.status_acknowledged)
    OutputStatus.COPIED_TO_CLIPBOARD -> context.getString(R.string.status_copied)
    OutputStatus.FAILED -> context.getString(R.string.status_failed)
}

fun localizedErrorExplanation(context: Context, errorCode: String?): String = when (errorCode) {
    "NO_ACTIVE_TRANSPORT" -> context.getString(R.string.err_no_transport)
    "HID_NOT_CONNECTED" -> context.getString(R.string.err_hid_not_connected)
    "HID_UNSUPPORTED_CHARS" -> context.getString(R.string.err_hid_unsupported)
    "GATT_NOT_READY" -> context.getString(R.string.err_gatt_not_ready)
    "CLIPBOARD_ERROR" -> context.getString(R.string.err_clipboard)
    "ERR_DB_WRITE" -> context.getString(R.string.err_db_write)
    null -> ""
    else -> context.getString(R.string.err_unknown, errorCode)
}
