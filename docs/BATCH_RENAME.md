# Batch rename

Select two or more files in a directory and choose **Rename** from the selection menu.
One selected file opens the usual rename dialog.

The preview initially follows the order in which you selected the files. Use the up and down
buttons beside files at the bottom of the dialog to change this order. Numbering updates with
the preview. Files that do not match a search pattern do not consume a number.

Use **Replace text** to search and replace part of a name, or **Template** to replace the whole
name with a pattern. File extensions are kept by default, including compound extensions such
as `.tar.gz`. Disable **Keep file extension** to work on the entire name. Directory names are
always handled as a whole.

The **Counter**, **Name**, **Date**, and **Time** buttons insert patterns at the cursor. The
simple tokens work in both replacement text and templates:

| Pattern | Meaning |
| --- | --- |
| `[name]` | Original name (without the extension when **Keep file extension** is on) |
| `[n]` | Counter using the number fields (default start: 1) |
| `[date]` | File date as `yyyy-MM-dd` |
| `[time]` | File time as `HH-mm-ss` |
| `[[n]]` | The literal text `[n]` |

The number fields set `[n]`'s start, increment, and digit padding. Defaults produce `001`, `002`,
`003`, … . Use padding 0 for no leading zeroes. Dates and times use each file's creation time
when available; otherwise, they use its last modified time, in the device's time zone.

For example, `[date]_[n]` produces names such as `2026-10-06_001.jpg`,
`2026-10-06_002.jpg`, and so on.

### Advanced syntax

The patterns below remain available for advanced templates and regular-expression replacement
strings. Legacy counter settings accept signed integers, a nonzero increment, and padding from
0 to 20. Each legacy counter has its own settings; all matches in a file share its counter value.
Legacy dates also support the device's locale for month and weekday names.

| Pattern | Meaning |
| --- | --- |
| `${}` | Counter starting at zero |
| `${start=1}` | Counter starting at one |
| `${padding=3}` | Counter padded to at least three digits |
| `${increment=2}` | Counter increasing by two per matching file |
| `${start=1;padding=3;increment=2}` | Combined settings: `001`, `003`, `005`, … |
| `$YYYY`, `$YY`, `$Y` | Full year, last two digits, last digit |
| `$MMMM`, `$MMM` | Full and abbreviated month names |
| `$MM`, `$M` | Month with and without a leading zero |
| `$DDDD`, `$DDD` | Full and abbreviated weekday names |
| `$DD`, `$D` | Day with and without a leading zero |
| `$hh`, `$h` | 24-hour clock hour with and without a leading zero |
| `$mm`, `$m` | Minute with and without a leading zero |
| `$ss`, `$s` | Second with and without a leading zero |
| `$fff`, `$ff`, `$f` | Three, two, or one leading digits of milliseconds |
| `$$` | Literal dollar sign |

An advanced template such as `Photo_$YYYY-$MM-$DD_${start=1;padding=3}` produces
`Photo_2026-10-06_001.jpg`, `Photo_2026-10-06_002.jpg`, and so on.

Enable **Use regular expressions** for Android's Java regular-expression syntax. Replacement
strings support numeric capturing groups such as `$1` and `$2`, along with the variables
above. For example, search for `^(.*)-(\d+)$` and replace with `$2_$1` to change
`photo-12.jpg` to `12_photo.jpg` while keeping its extension.

The Rename button is disabled for invalid expressions, invalid names, duplicate output names,
or conflicts with files outside the selection. Previewing never changes files. The batch job
also checks current destinations before execution, supports swaps within the selection, and
attempts to restore the original names if execution fails. If recovery cannot be verified,
the error lists locations and parent folders to inspect before trying again. Storage providers
can impose additional naming restrictions; a provider changing a requested name stops the
operation and triggers recovery.
