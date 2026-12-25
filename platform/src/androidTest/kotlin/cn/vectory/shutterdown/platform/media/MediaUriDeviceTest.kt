// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.platform.media

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.vectory.shutterdown.core.SourceProbe
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** URI/policy fixtures only; does not read a user's MediaStore or prove original access/deletion semantics. */
@RunWith(AndroidJUnit4::class)
class MediaUriDeviceTest {
    @Test fun pickerAndDocumentUrisAreNotInventedCanonicalImageIds() {
        assertTrue(AndroidMediaSource.isCanonicalImageItem(Uri.parse("content://media/external_primary/images/media/123")))
        assertFalse(AndroidMediaSource.isCanonicalImageItem(Uri.parse("content://media/picker/0/com.android.providers.media.photopicker/media/123")))
        assertFalse(AndroidMediaSource.isCanonicalImageItem(Uri.parse("content://com.android.providers.media.documents/document/image%3A123")))
        assertFalse(AndroidMediaSource.isCanonicalImageItem(Uri.parse("content://media/external_primary/images/media/123?requireOriginal=1")))
        assertFalse(AndroidMediaSource.isCanonicalImageItem(Uri.parse("file:///storage/image.jpg")))
        assertFalse(AndroidMediaSource.isCanonicalImageItem(Uri.parse("content://media/external_primary/images/media/-1")))
    }

    @Test fun unvalidatedPickerProbeAndOriginalRehashFailClosedWithoutOpeningAProvider() {
        val source = AndroidMediaSource(InstrumentationRegistry.getInstrumentation().targetContext)
        val picker = "content://media/picker/0/com.android.providers.media.photopicker/media/123"
        assertEquals(SourceProbe.UNKNOWN, source.probe(picker))
        assertFalse(MediaStoreValidationPolicy.Unvalidated.originalBytesVerified(Uri.parse("content://media/external_primary/images/media/123")))
        assertFalse(MediaStoreValidationPolicy.Unvalidated.absenceProbeVerified(Uri.parse("content://media/external_primary/images/media/123")))
    }
}
