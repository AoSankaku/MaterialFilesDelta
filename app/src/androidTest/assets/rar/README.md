These multipart RAR fixtures are decoded from the libarchive v3.8.2 test suite:
https://github.com/libarchive/libarchive/tree/v3.8.2/libarchive/test

- `test_rar_multivolume_single_file.part{1,2,3}.rar`: a stored RAR4 file crossing
  three volumes. `LibarchiveAddingTest.html` has 20,111 bytes and CRC32 `5E05A663`.
- `test_read_format_rar5_multiarchive.part{01..08}.rar`: two compressed RAR5
  entries crossing eight volumes. CRC32: `bsdcat_test` = `35277473`,
  `bsdtar_test` = `E59665F8`.

The expected values come from libarchive's format tests (the RAR4 CRC is also
reported by 7-Zip). See `LICENSE.libarchive` for the upstream copyright/license.
The filenames are deliberately changed by the device tests to cover modern,
legacy, padded, and case-insensitive volume discovery.
