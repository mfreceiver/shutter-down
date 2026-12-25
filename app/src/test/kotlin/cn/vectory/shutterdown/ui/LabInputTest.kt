// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import org.junit.Assert.*
import org.junit.Test

class LabInputTest {
    @Test fun degreeStepsWrapWithoutLosingOneDegreePrecision() {
        assertEquals(359, rotateBy(0, -1))
        assertEquals(0, rotateBy(359, 1))
        assertEquals(91, rotateBy(1, 90))
    }
}
