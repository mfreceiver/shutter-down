// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

data class SendSession(
    val ids: Set<String>,
    val source: SelectionState? = null,
    val submittingTargetId: String? = null,
    val error: String? = null,
    val success: SendSuccess? = null,
)

data class SendSuccess(val ids: Set<String>, val label: String)
