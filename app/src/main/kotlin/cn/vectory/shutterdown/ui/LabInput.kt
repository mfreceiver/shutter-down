// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

fun rotateBy(current: Int, increment: Int): Int = Math.floorMod(current + increment, 360)
