# Pairs of files with a known relation

`cases.json` lists 42 pairs, and `KnownCasesTest` checks them. Each has the old and the new file, the truth (`same`: the new one was made from the old one; `sibling`: both come from the same template; `unrelated`), the confidence that the processor should give, and how much of the new and of the old file is shared.

Notes that start with "KNOWN" mark cases where the method is wrong or weak. They are here so that a change in either direction is noticed.

| Files | Source |
|---|---|
| `policy*`, `bundle.zip` | Texts from [github/site-policy](https://github.com/github/site-policy), in the public domain (CC0), with generated edits |
| `udhr_*` | The Universal Declaration of Human Rights in Hindi, Chinese and Arabic, from the [UDHR in Unicode](https://www.unicode.org/udhr/) project, with generated edits |
| `licence_*` | The MIT licence template with invented owners |
| `customers*`, `survey*`, `short*` | Generated. All names, addresses and answers are invented |
