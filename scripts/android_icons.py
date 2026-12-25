#!/usr/bin/env python3
"""Writes the phone app's icons (ui/theme/ChayaIcons.kt) from Material Symbols Rounded, weight 400 (Apache 2.0).

One set, one weight, outlined: an icon is filled only where being filled means something (the place shown, play and pause
inside a solid button, a page that is bookmarked). To add one, add its line to ICONS and run:

    npm pack @material-symbols/svg-400@0.51.0 && tar xzf material-symbols-svg-400-0.51.0.tgz
    python3 scripts/android_icons.py package/rounded
"""
import re
import sys
from pathlib import Path

OUT = Path(__file__).resolve().parent.parent / 'app/src/main/java/com/chaya/app/ui/theme/ChayaIcons.kt'

# Chaya's name for it: the symbol, and "mirror" for one that turns round in a right-to-left language
ICONS = {
    'Add': 'add',
    'Appearance': 'contrast',
    'ArrowBack': 'arrow_back mirror',
    'ArrowForward': 'arrow_forward mirror',
    'Bedtime': 'bedtime',
    'Captions': 'closed_caption',
    'CaptionsOff': 'closed_caption_disabled',
    'Check': 'check',
    'CheckCircle': 'check_circle-fill',
    'ChevronDown': 'keyboard_arrow_down',
    'ChevronRight': 'keyboard_arrow_right mirror',
    'Close': 'close',
    'Cut': 'content_cut',
    'Delete': 'delete',
    'Document': 'description',
    'Done': 'download_done',
    'Download': 'download',
    'Edit': 'edit',
    'Error': 'error',
    'FastForward': 'fast_forward-fill',
    'FastRewind': 'fast_rewind-fill',
    'FolderZip': 'folder_zip',
    'Forward10': 'forward_10',
    'Fullscreen': 'fullscreen',
    'FullscreenExit': 'fullscreen_exit',
    'Globe': 'public',
    'Grid': 'grid_view',
    'History': 'history',
    'Home': 'home',
    'HomeFilled': 'home-fill',
    'Import': 'library_add',
    'Library': 'video_library',
    'LibraryFilled': 'video_library-fill',
    'List': 'view_list mirror',
    'Lock': 'lock',
    'LockOpen': 'lock_open',
    'More': 'more_vert',
    'Movie': 'movie',
    'MusicNote': 'music_note',
    'OpenInNew': 'open_in_new mirror',
    'Paste': 'content_paste',
    'Pause': 'pause-fill',
    'Pictures': 'photo_library',
    'Play': 'play_arrow-fill',
    'PlaybackSettings': 'settings',
    'Refresh': 'refresh',
    'Repeat': 'repeat',
    'Replay10': 'replay_10',
    'Search': 'search',
    'Settings': 'tune',
    'Share': 'share',
    'Shield': 'shield',
    'ShieldFilled': 'shield-fill',
    'Sound': 'graphic_eq',
    'Sparkle': 'wand_stars',
    'Speed': 'speed',
    'Star': 'star',
    'StarFilled': 'star-fill',
    'Stream': 'stream',
    'Toc': 'list mirror',
    'Translate': 'translate',
}

HEAD = '''package com.chaya.app.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/**
 * Chaya's icons: Material Symbols Rounded at one weight (Apache 2.0), outlined, and filled only where that means something
 * (DESIGN.md, Icons). Written by scripts/android_icons.py: add an icon there, not here.
 */
object ChayaIcons {
'''

TAIL = '''}

/** A symbol on Material Symbols' own 960-unit grid, whose foot is at zero; at 24dp its line is 1.5dp. */
private fun symbol(name: String, path: String, mirror: Boolean = false): ImageVector =
    ImageVector.Builder(name, 24.dp, 24.dp, viewportWidth = 960f, viewportHeight = 960f, autoMirror = mirror)
        .addGroup(translationY = 960f)
        .addPath(addPathNodes(path), fill = SolidColor(Color.Black))
        .clearGroup()
        .build()
'''


def main(folder: Path) -> None:
    lines = [HEAD]
    for name, spec in ICONS.items():
        symbol, *mirror = spec.split()
        paths = re.findall(r'<path d="([^"]+)"', (folder / f'{symbol}.svg').read_text())
        assert len(paths) == 1, f'{symbol} has {len(paths)} paths'
        end = ', mirror = true' if mirror else ''
        lines.append(f'    val {name}: ImageVector by lazy {{ symbol("{name}", "{paths[0]}"{end}) }}\n')
    OUT.write_text(''.join(lines) + TAIL)


if __name__ == '__main__':
    main(Path(sys.argv[1]))
