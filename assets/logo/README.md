# Goose Mobile — logo / логотип

PNG versions of the app logo. **English** · [Русский](#логотип--по-русски)

| File | Size | What it is |
|---|---|---|
| `goose-mobile-logo-1024.png` | 1024 px | launcher tile with the rounded-corner mask — use this one when in doubt |
| `goose-mobile-logo-512.png` | 512 px | same tile, store/README size |
| `goose-mobile-logo-256.png` | 256 px | same tile, small |
| `goose-mobile-logo-1024-full.png` | 1024 px | full square tile, no mask |
| `goose-mobile-logo-1024-circle.png` | 1024 px | circular mask (avatars) |
| `goose-mark-1024.png` | 1024 px | the goose alone on a transparent background |
| `goose-mark-512.png` | 512 px | the same mark, small |

The source of truth is **not** a PNG here, it is the vector drawable the
launcher uses:

```
src/app/src/main/res/drawable/ic_launcher_background.xml   the tile
src/app/src/main/res/drawable/ic_launcher_foreground.xml   the goose
src/app/src/main/res/values/colors_logo.xml                the palette
```

Every PNG in this directory is rendered from those files by
`tools/make_icons.py`, so the icon on the phone and these pictures cannot
drift apart:

```bash
make icons          # mipmaps in src/app/src/main/res/mipmap-* + these PNGs
```

Two rules the renderer follows — the scale rule is described in the header of
`tools/make_icons.py`, the alpha rule in
[docs_en/decisions.md §32](../../docs_en/decisions.md):

- the artwork is scaled by its own bounding box, so it fills the same ~82% of
  the tile that the adaptive icon shows behind the launcher mask;
- alpha is written as a 0..255 byte and the file is read back after writing —
  a PNG that came out almost fully transparent fails the build instead of
  shipping blank.

`goose-mark-*` drops the `glow` layer of the artwork: under the launcher mask
that soft radial highlight reads as a shine behind the wing, on a transparent
background it reads as a dirty triangle.

The mark is light on purpose. On a white background use a tile, not the mark.

## Логотип — по-русски

PNG-версии логотипа приложения.

| Файл | Размер | Что это |
|---|---|---|
| `goose-mobile-logo-1024.png` | 1024 px | плитка лаунчера со скруглением углов — вариант по умолчанию |
| `goose-mobile-logo-512.png` | 512 px | та же плитка, размер для стора и README |
| `goose-mobile-logo-256.png` | 256 px | та же плитка, мелкая |
| `goose-mobile-logo-1024-full.png` | 1024 px | полная квадратная плитка, без маски |
| `goose-mobile-logo-1024-circle.png` | 1024 px | круглая маска (аватары) |
| `goose-mark-1024.png` | 1024 px | гусь отдельно, на прозрачном фоне |
| `goose-mark-512.png` | 512 px | тот же знак, мелкий |

Источник правды — не PNG здесь, а vector drawable, который берёт лаунчер:
`ic_launcher_background.xml` (плитка), `ic_launcher_foreground.xml` (гусь) и
`colors_logo.xml` (палитра). Все файлы каталога рисует `tools/make_icons.py`,
поэтому значок на телефоне и эти картинки не могут разойтись:

```bash
make icons          # mipmap-и в src/app/src/main/res/mipmap-* + эти PNG
```

Два правила растеризатора: арт масштабируется по собственному габариту (те же
~82% плитки, что видны под маской лаунчера) — это описано в шапке
`tools/make_icons.py`, а альфа пишется байтом 0..255 и файл читается обратно
после записи, так что почти полностью прозрачный PNG роняет сборку, а не уезжает
пустым, — это [docs_ru/decisions.md §32](../../docs_ru/decisions.md).

В `goose-mark-*` убран слой `glow`: под маской лаунчера этот мягкий radial
градиент читается как блик за крылом, а на прозрачном фоне — как грязный
треугольник.

Знак светлый намеренно: на белом фоне используйте плитку, а не знак.
