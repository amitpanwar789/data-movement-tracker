# Scope

This document sets the boundary of the project: what it must do well first, and what waits.

**Status:** the first three steps of the [order of work](#order-of-work) are built and tested. The fourth, a real AWS account, is planned and has not been started.

## The problem

A file in S3 is downloaded, changed on a laptop, and uploaded again under another name. S3 records two unrelated events. Nothing says that the second file came from the first.

This project rebuilds that connection. For any file in S3, it answers:

1. Where did this file come from?
2. Where did its content go?
3. Who moved it, and when?
4. **How sure are we, and why?**

## In scope

- **Source:** S3 uploads, downloads, copies and deletes, taken from CloudTrail records. Versioning is on for every bucket.
- **Links between file versions**, each with its evidence and a confidence:

| What happened | How it is recognised | Confidence |
|---|---|---|
| Copied inside S3 | The event names the source | Certain |
| Downloaded and uploaded unchanged | Same person within 24 hours, same SHA-256. Works for every file type | High |
| Saved in another format, such as Word to PDF or Excel to CSV | Same person within 24 hours, and the same content | High |
| Edited, or put into a larger file | Same person within 24 hours, and most of the same content | Probable |
| Only a part was used | Same person within 24 hours, and some of the same content | Possible |

- **The history of one file:** every version, who created it, who read it, and which files came from it.

## What we can say about an edit

S3 never sees the edit itself, because it happens on somebody's computer. So the system can say:

> Yash downloaded `report.docx` at 10:00 and uploaded `final.pdf` at 10:30. 78% of the text in the new file is also in the old one.

It cannot say who typed the change, or what happened between 10:00 and 10:30. It must never claim more than this.

## File types

There is no list of allowed file extensions, because an extension is only a name. The type is detected from the content, and **every file is tracked at one of two levels**.

| Level | What it finds | File types |
|---|---|---|
| **1. Whole file** | Copies and unchanged uploads, also under a new name | **All types**, including images, video, scanned PDFs, Parquet, encrypted files and anything unknown |
| **2. Content** | Also edited files and exports to another format | **Text:** `.txt`, `.csv`, `.tsv`, `.json`, `.xml`, `.yaml`, `.md`, `.html`, `.log`, `.sql` and source code<br>**Documents:** `.pdf`, `.docx`, `.doc`, `.odt`, `.rtf`<br>**Spreadsheets:** `.xlsx`, `.xls`, `.ods`<br>**Presentations:** `.pptx`, `.ppt`, `.odp`<br>**Compressed:** `.zip` and `.gz` with one of these inside |

Later candidates for level 2, in this order: Parquet and Avro, which are common in S3 data lakes; e-mail files; scanned PDFs, which need text recognition.

A file that cannot be read stays at level 1, and the UI says why: no text, locked with a password, damaged, too large, or too slow to read. It is never ignored. An empty file is stored but never linked, because all empty files are the same.

## How content is compared

**Example.** Yash downloads `policy.docx` and `trip.docx`. Later he uploads `final.pdf`: the policy, with "Mumbai" changed to "Chennai" and a new paragraph.

| Step | What happens |
|---|---|
| 1. Take out the text | The type is found from the content, not from the name. [Apache Tika](https://tika.apache.org/) reads documents; plain text, JSON, XML and CSV have small readers of their own |
| 2. Clean it | Only letters and digits, in lower case: `ourcustomerdataisstoredin…`. Layout, punctuation and spaces make no difference |
| 3. Cut it | **Text:** every group of 20 neighbouring characters. **Tables, additionally:** every pair of values in the same row |
| 4. Drop common pieces | A group that occurs more than twice in the same document, such as a footer, and a pair of two values that are both in many rows, such as "yes" and "India". Every similar file has them, so they say nothing about the origin |
| 5. Turn each piece into a number | The first 8 bytes of its HMAC-SHA256, with a secret key. The text is never stored |
| 6. Compare | Count the numbers that both files have |
| 7. Decide | 87% of `final.pdf` is in `policy.docx`, and nothing of it is in `trip.docx`. So `policy.docx` is the probable source |

The Playground shows this example, without `trip.docx`, as the story "Word file, edited and saved as PDF":

![The path from policy.docx to final.pdf, with the evidence for the link](images/edited-file.png)

Two shares are calculated, because they answer different questions:

- **Share of the new file:** shared pieces / pieces of the new file. *How much of it is known?*
- **Share of the old file:** shared pieces / pieces of the old file. *How much of it was taken?* A zip can contain a whole downloaded file and much more. Then only this share is high.

| Rule | Confidence |
|---|---|
| Both shares at least 95%, for the text or for the table, and both files have a similar amount of text | High |
| At least 60% of the new file is known, or at least 95% of the old file was taken | Probable |
| At least 20% of the new file is known, or at least 60% of the old file was taken | Possible |
| Less, or fewer than 8 shared pieces | No known source |

If several downloaded files match, the one with the higher confidence wins, then the higher share of the new file, then of the old file, then the latest download.

A few details decide whether this works in practice:

- A text with fewer than 300 letters and digits is not compared. A few common sentences would already look like the same file.
- The first row of a table is not used, because every table of the same kind has the same column names.
- `12.80` and `12.8` are the same value in a table, and so are `2024-01-31` and `2024-01-31 00:00:00`. Excel and other programs change this when they save a file.
- If less than a fifth of a text's groups are different, it is something like a list of answers or a log, and its text is not compared.

Shared PAN, Aadhaar or card numbers still count as well: at least 10, and at least half of those in the new file, make a link probable. This finds sources that the text alone cannot, for example when a list was sorted in another way.

### Why this works

The order of the pieces is not compared, but every piece overlaps the next one by 19 characters. So two files that share many pieces share whole passages. "Asha pays Ravi 500 rupees every month" and "Ravi pays Asha 500 rupees every month" have the same words, but not one piece in common.

The method is well known. Andrei Broder described it in 1997 in *[On the resemblance and containment of documents](https://www.cs.princeton.edu/courses/archive/spring13/cos598C/broder97resemblance.pdf)*, where the share of the new file is called containment. *[Winnowing](https://theory.stanford.edu/~aiken/publications/papers/sigmod03.pdf)* (2003), the basis of the plagiarism checker MOSS, uses groups of characters without spaces.

### How well it works

These numbers come from an attempt to break the method. A separate program was written in Python from the description above, and tried on real files that were not used to choose the rules:

| Real files | Pairs | At least probable | Possible | No link |
|---|---|---|---|---|
| **Related:** a page of the Python or Git manual and its next version | 96 | 94 | 1 | 1 |
| **Related:** the same text as Word, PDF, ODT, RTF, HTML, slides or in a zip | 210 | 210 | 0 | 0 |
| **Related:** a table and the same table with its rows in another order | 28 | 25 | 1 | 2 |
| **Related:** a table and half of its rows | 28 | 25 | 2 | 1 |
| *Unrelated:* manual pages, company policies and logs | 4,410 | **0** | 12 | 4,398 |
| *Unrelated, but from the same template:* licence files of different projects | 596 | **152** | 8 | 436 |

- If all four versions of a page were downloaded, the right version was found in 94 or 95 of 96 cases.
- 8 of the 28 tables were generated. The table rows were measured before the last rule for repeated text was added.
- The last line is the main weakness. See [below](#what-it-cannot-recognise).

The attempt also changed the method. The first version missed zip files with several downloads, and it was highly confident that two unrelated surveys were the same file. Both are repaired. 42 pairs of files, including those where the method is still wrong, are now a test (`KnownCasesTest`). For 37 of them, the processor and the Python program calculate the same shares within 2 points. For the other 5 the processor reads the file better.

### Large files

Up to 32,768 numbers are stored for each file and kind, which is all of them for a text of about 13 pages. For a longer text, only the numbers that can be divided by 2 are kept, or by 4, 8, 16 and so on, until they fit. The same passage always keeps the same numbers, so two files can still be compared. If they kept different samples, only the numbers that belong to both count.

A small part of a very large file leaves few numbers to compare. With fewer than 50, a link is never more than possible.

### The secret key

Without the key, the numbers say nothing about the text. **With the key and the numbers, the text could be rebuilt:** whoever knows 20 characters can try each possible next one, and see whether its number exists. Therefore:

- The key for content (`CONTENT_KEY`) is not the key for personal data, and only the processor has it.
- The demo keys are public, so the processor refuses them unless `ALLOW_DEMO_KEYS` is set.
- Keep the key in a secret store, and never next to the database or its backups.
- Every row says which key made it. After a change of the key, old and new files can no longer be compared until the old files are read again. That is not automated yet, so change the key only if it may have leaked.

### Reading files safely

Files come from anybody, and a broken or malicious one can use up all memory or never finish.

- Text is taken out and cleaned in **separate processes**, which are stopped after 30 seconds and may use 256 MB each. They get no passwords and no keys, but they run as the same user as the processor. So they protect against broken files and simple attacks, not against somebody who can run code through a mistake in a parser.
- If a file is too slow, or its process dies, it is tried again, at most three times. After that, only its hash is used.
- An event is stored first, and its file is read afterwards by other threads, outside any database transaction. So a slow file never stops the events behind it.
- Limits: 50 MB for a file, 10 million characters of text, 200 MB unpacked from one archive. A larger file still gets its hash.

## What it cannot recognise

| Situation | What happens |
|---|---|
| **Files from the same template**, such as contracts or licences | They share most of their text, so they can be linked although neither was made from the other. The real source still wins if it was downloaded too |
| Tables with few different values, such as survey answers | Often recognised only while they stay unchanged. And two unrelated ones can be linked as "possible" |
| A very short text, or a small part of a very large file | Under 300 letters and digits: only an unchanged file is found. 500 characters out of a text of 4.8 million were missed in 17 of 30 cases |
| All numbers of a table recalculated, or dates written in another order (31/01/2024 and 2024-01-31) | Often missed |
| A wide spreadsheet saved as PDF | Its columns are spread over several pages or cut off, so 5 of 9 were missed |
| JSON that lists the values by column | Missed. One record after the other works |
| Chinese, Japanese and Korean | Unchanged text works. An edit costs about twice as much as in English, because one character says more |
| Text that was translated, rewritten, or changed on purpose to hide it | Missed. One extra letter after every 19 is enough |
| Images, sound, video, scans, and files with a password | Only an unchanged file is found |

So a link always means "this person downloaded a file that shares this much content". It is evidence, not proof.

## Out of scope for now

| Topic | Why |
|---|---|
| Other storage, such as Google Drive or SharePoint | One source must work well first. The event format already allows more |
| What happens on a laptop | It needs an agent on every computer |
| Several sources for one file | A zip with five downloaded files is linked to only one of them, the strongest match |
| Files passed to a colleague by e-mail or chat | The colleague never downloaded them from S3, so there is no read to connect |
| Images, audio, video and scans at level 2 | They need other techniques |

**Built, and kept as it is:** the AI gateway, the detection of personal data, and policies with alerts. They use the lineage and stay tested, but get no new features until the scope above is complete. The gateway also shows that a second source fits the same design.

## Order of work

| Step | Status |
|---|---|
| 1. Track every file type at level 1 | Done |
| 2. Compare content at level 2, and stop depending on personal data for links | Done |
| 3. Limit the time and memory for reading a file, outside the database transaction | Done |
| 4. Run with real S3 events | Planned |

**Done means:** a test with real files for each row of the tables above, unrelated files that are not linked, and the same links whatever the order in which events arrive. The tests are in `SimilarFilesTest`, `FileTypesIT`, `ArrivalOrderIT` and `e2e/test_e2e.py`.
