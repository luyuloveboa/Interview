# Solutions (reference only)

Worked solutions by the author. Do not copy these into `src/` — the
`src/` starters are intentionally left as TODOs for practice.

- Spreadsheet with Formula Evaluation (`spreadsheet/Spreadsheet.java`):
  follow-up API — `boolean setCell` with cycle rejection, cached O(1)
  `getCell`. To run it against the pack tests (from `coding-questions/`):

  ```
  javac -d out solutions/spreadsheet/Spreadsheet.java test/spreadsheet/SpreadsheetTest.java test/testutil/Check.java
  java -cp out SpreadsheetTest
  ```

  Do not compile it together with the `src/` starter: both define class
  `Spreadsheet` in the default package, so compiling both at once fails.
