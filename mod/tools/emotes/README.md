# Chat emote atlas

Rebuild with `python3 mod/tools/emotes/generate.py` (Python Pillow and system
librsvg/cairo). Runtime uses one RGBA atlas and the generated catalog/UV map.
Shortcodes stay readable on the wire. A disposable chat layout copy uses private
glyphs for line breaking, widths, hit testing and RGBA textured quads. Original
messages and source copy metadata retain the shortcode text. Both adapters draw textured quads directly from the same registered atlas; modern
font glyph metrics and quads reference it without allocating separate glyph textures.
