# Scope

This document sets the boundary of the project: what it must do well first, and what waits.

**Status:** agreed direction. The tables say what works today and what is planned.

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

| What happened | How it is recognised | Confidence | Status |
|---|---|---|---|
| Copied inside S3 | The event names the source | Certain | Works |
| Downloaded and uploaded unchanged | Same person within 24 hours, same SHA-256 | High | Works for `.csv`, `.json` and `.txt`; planned for every file type |
| Downloaded, edited, then uploaded | Same person within 24 hours, and much of the same content | Probable | Works only through shared PAN, Aadhaar or card numbers; **planned for any text content** |
| Exported to another format, then uploaded, such as Word to PDF | As above, because only the text is compared | Probable | Planned |

- **The history of one file:** every version, who created it, who read it, and which files came from it.

## What we can say about an edit

S3 never sees the edit itself, because it happens on somebody's computer. So the system can say:

> Yash downloaded `report.docx` at 10:00 and uploaded a changed version as `final.pdf` at 10:30. 78% of the new file is also in the old one.

It cannot say who typed the change, or what happened between 10:00 and 10:30. It must never claim more than this.

## File types

There is no list of allowed file extensions, because an extension is only a name. The type is detected from the content, and **every file is tracked at one of two levels**.

| Level | What it finds | File types |
|---|---|---|
| **1. Whole file** | Copies and unchanged uploads, also under a new name | **All types**, including images, video, scanned PDFs, Parquet, encrypted files and anything unknown |
| **2. Content** | Also edited files and exports to another format | **Text:** `.txt`, `.csv`, `.tsv`, `.json`, `.xml`, `.yaml`, `.md`, `.html`, `.log`, `.sql` and source code<br>**Documents:** `.pdf`, `.docx`, `.doc`, `.odt`, `.rtf`<br>**Spreadsheets:** `.xlsx`, `.xls`, `.ods`<br>**Presentations:** `.pptx`, `.ppt`, `.odp`<br>**Compressed:** `.zip` and `.gz` with one of these inside |

Later candidates for level 2, in this order: Parquet and Avro, which are common in S3 data lakes; e-mail files; scanned PDFs, which need text recognition.

A file that is too large or takes too long to read stays at level 1. It is never ignored.

### How content is compared

1. Extract the text. [Apache Tika](https://tika.apache.org/) reads all the types above with one library; this was tried with at least one generated file for nearly every type.
2. Cut the text into small groups of neighbouring words.
3. Store a keyed fingerprint of a fixed sample of these groups. The text itself is never stored.
4. The share of the new file's fingerprints that are also in the downloaded file decides about the link.

Comparing whole lines would be simpler, but it fails when a file changes its format. An experiment with generated files and LibreOffice exports shows the difference. Each number is the share of the new file that was found in the old one:

| Old and new file | Whole lines | Groups of 3 words | Groups of 5 words |
|---|---|---|---|
| Word, edited | 69% | 80% | 78% |
| **Word, saved as PDF** | **1%** | **100%** | **100%** |
| Word, edited and saved as PDF | 1% | 80% | 78% |
| Excel, edited and saved as CSV | 90% | 96% | 91% |
| **Excel, one column added** | **0%** | **75%** | **45%** |
| CSV, converted to JSON | 0% | 9% | 0% |
| *Unrelated reports from the same template* | 9% | 8% | 8% |
| *Unrelated customer tables* | 0% | 13% | 0% |

- Related files were at 75% or more with groups of 3 words, and unrelated ones at 13% or less. Converting a table to JSON is the exception, because the field names come between the values.
- Saving a file in a sister format, such as Word to RTF or HTML, Excel to ODS, or CSV to XML, kept 99% to 100% of the word groups. Whole lines found nothing in several of these cases.
- Storing only every eighth group gave the same result within 3 points. That matters, because storing fingerprints is the slowest step for large files.
- These files were small and generated. The group size and the limit for a link must be confirmed with real documents.

### Reading files safely

Files come from anybody, and a broken or malicious file can use up all memory or never finish. So reading has a time limit, a size limit and a memory limit, and it happens outside the database transaction. A file that fails falls back to level 1.

## Out of scope for now

| Topic | Why |
|---|---|
| Other storage, such as Google Drive or SharePoint | One source must work well first. The event format already allows more |
| What happens on a laptop | It needs an agent on every computer |
| Files merged from several sources | A file has one source for now. The strongest match wins |
| Files passed to a colleague by e-mail or chat | The colleague never downloaded them from S3, so there is no read to connect |
| Images, audio, video and scans at level 2 | They need other techniques |

**Built, and kept as it is:** the AI gateway, the detection of personal data, and policies with alerts. They use the lineage and stay tested, but get no new features until the scope above is complete. The gateway also shows that a second source fits the same design.

## Order of work

1. Track every file type at level 1.
2. Compare content at level 2, and stop depending on personal data for links.
3. Limit the time and memory for reading a file, outside the database transaction.
4. Run with real S3 events.

**Done means:** a test for each row of the two tables above that says "planned", with unrelated files that must not be linked, and correct links whatever the order in which events arrive.
