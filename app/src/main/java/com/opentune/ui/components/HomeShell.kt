package com.opentune.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp

/**
 * Home's shape before Home exists: the greeting row, a quick-picks block,
 * two shelves and the dock, in the geometry the real screen lands in, so
 * the opening's dive reveals a composed page and never a blank field.
 *
 * Deliberately inert. It reads no state, collects no flow, starts no
 * effect and animates nothing — the shimmering placeholder used inside
 * Home collects settings and redraws every frame, which is exactly the
 * competition the opening's first frames cannot afford. These are static
 * boxes in the theme's own colours; they are drawn once under the opaque
 * opening field and replaced, still under it, by the real app.
 */
@Composable
internal fun OpeningHomeShell(modifier: Modifier = Modifier) {
    val block = MaterialTheme.colorScheme.surfaceContainerHighest
    Box(
        modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            // Nothing here is content: keep it out of accessibility.
            .clearAndSetSemantics {},
    ) {
        Column(Modifier.fillMaxSize()) {
            GreetingRow(block)
            QuickPicksBlock(block)
            ShelfBlock(block)
            ShelfBlock(block)
        }
        DockBlock(
            block,
            Modifier
                .align(Alignment.BottomCenter)
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(bottom = 12.dp),
        )
    }
}

/** Home's header: greeting over name, the round buttons beside the pair. */
@Composable
private fun GreetingRow(block: Color) {
    Row(
        Modifier
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.statusBars)
            .padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            ShellBlock(block, Modifier.width(140.dp).height(20.dp))
            ShellBlock(block, Modifier.padding(top = 6.dp).width(190.dp).height(36.dp))
        }
        ShellBlock(block, Modifier.size(48.dp), CircleShape)
        ShellBlock(block, Modifier.size(48.dp), CircleShape)
    }
}

/** A section title over three song rows, at the rows' own height. */
@Composable
private fun QuickPicksBlock(block: Color) {
    Column(Modifier.padding(top = 12.dp)) {
        ShellBlock(block, Modifier.padding(start = 20.dp).width(150.dp).height(22.dp))
        Spacer(Modifier.height(8.dp))
        repeat(3) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ShellBlock(block, Modifier.size(48.dp))
                Column(Modifier.padding(start = 14.dp)) {
                    ShellBlock(block, Modifier.width(180.dp).height(14.dp))
                    ShellBlock(block, Modifier.padding(top = 6.dp).width(110.dp).height(12.dp))
                }
            }
        }
    }
}

/** A shelf title over its cards, at the shelf placeholder's own sizes. */
@Composable
private fun ShelfBlock(block: Color) {
    Column(Modifier.padding(vertical = 12.dp)) {
        ShellBlock(block, Modifier.padding(start = 16.dp).width(160.dp).height(22.dp))
        Row(
            Modifier.padding(start = 16.dp, top = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            repeat(3) {
                Column {
                    ShellBlock(block, Modifier.size(144.dp), MaterialTheme.shapes.medium)
                    ShellBlock(block, Modifier.padding(top = 8.dp).width(110.dp).height(14.dp))
                }
            }
        }
    }
}

/** The dock's pill at its own height, with a mark per tab. */
@Composable
private fun DockBlock(block: Color, modifier: Modifier = Modifier) {
    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .height(64.dp)
            .clip(RoundedCornerShape(32.dp))
            .background(block),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceEvenly,
    ) {
        repeat(5) {
            ShellBlock(
                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.18f),
                Modifier.size(24.dp),
                CircleShape,
            )
        }
    }
}

@Composable
private fun ShellBlock(color: Color, modifier: Modifier = Modifier, shape: Shape = MaterialTheme.shapes.small) {
    Box(modifier.clip(shape).background(color))
}
