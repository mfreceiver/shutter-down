// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import android.app.Application
import cn.vectory.shutterdown.storage.VaultRepository

/**
 * Process-wide single [VaultRepository]. Room's invalidation tracker only notifies observers of the
 * instance that made a write, so multiple repository instances (one per ViewModel) missed each
 * other's changes — e.g. the library did not refresh after an import committed by another instance.
 * Every ViewModel now reuses this one instance; nobody calls close() on it (the process owns it).
 */
object SharedVaultRepository {
    @Volatile
    private var instance: VaultRepository? = null

    fun get(application: Application): VaultRepository =
        instance ?: synchronized(this) {
            instance ?: VaultRepository(application).also { instance = it }
        }
}
