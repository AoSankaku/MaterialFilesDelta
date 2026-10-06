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

The **Counter** and **Date** buttons insert common patterns at the cursor. Variables are based
on [PowerRename](https://learn.microsoft.com/en-us/windows/powertoys/powerrename).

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

Counter settings accept signed integers, with a nonzero increment and padding from 0 to 20.
Each counter in a pattern has its own settings; multiple matches in one filename share the
same counter value. Dates use each file's creation time when available, otherwise its last
modified time, in the device's time zone. Month and weekday names use the device's locale.

For example, the template `Photo_$YYYY-$MM-$DD_${start=1;padding=3}` can produce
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
