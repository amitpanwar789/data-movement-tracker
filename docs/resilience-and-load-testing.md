# How I tested failures and heavy load

Data Movement Tracker. Tested on 29 to 31 December 2026

This document explains what I broke on purpose, for how long, how the system reacted, and what the monitoring showed. It then does the same for the load tests.

**Contents**

1. [The short answer](#1-the-short-answer)
2. [The system in one picture](#2-the-system-in-one-picture)
3. [How I tested](#3-how-i-tested)
4. [Failure tests, one by one](#4-failure-tests-one-by-one)
5. [Harder experiments on the older version](#5-harder-experiments-on-the-older-version)
6. [Load tests](#6-load-tests)
7. [Overload and failures together](#7-overload-and-failures-together)
8. [What the tests found, and what I fixed](#8-what-the-tests-found-and-what-i-fixed)
9. [What is still weak or not tested](#9-what-is-still-weak-or-not-tested)
10. [Try it yourself](#10-try-it-yourself)

---

## 1. The short answer

- **Failures:** I ran 19 failure scenarios and recorded them. I stopped, killed or froze the processor, Postgres, Kafka, the connector, the gateway and the AI provider, and I sent malicious files. In 18 of them, no event was lost and none was stored twice. In the other one, I deleted events from Kafka on purpose. The monitoring noticed it. Those events came back only because the connector was restarted later and sent its files again.
- **Monitoring:** the right alert appeared between about 15 seconds and 3 minutes after each failure, depending on the kind of problem.
- **Load:** on my 4-core test machine, one processor handles about 290 small events per second, including reading the files and finding their sources. Before files were compared by their content, it was about 440. In most cases, the limit is Postgres, not the processor.
- **Both together:** I sent 360,000 events in 4 minutes to two processors, more than the system could handle, and killed a processor and Postgres in the middle. All 360,000 were stored.
- **Not everything is good.** Section 9 lists what is still weak.

---

## 2. The system in one picture

```
S3 log files --> S3 connector --+
                                +--> Kafka --> Processor --> Postgres --> Web UI
AI prompts ----> AI gateway ----+  (the queue)
                     |
                     +--> AI provider (only after Kafka has the event)
```

| Part | Its job |
|---|---|
| **S3 connector** | Reads the log files that say who uploaded, copied or downloaded which file |
| **AI gateway** | Checks each AI prompt, records it, and only then sends it to the AI |
| **Kafka** | The queue. Events wait here until somebody processes them |
| **Processor** | Saves each event, reads the files, raises alerts and finds where data came from |
| **Postgres** | The database |
| **Prometheus and Grafana** | The monitoring. They read numbers from every service every 5 seconds |

**Words I use below**

- **Event:** one thing that happened, such as "Yash downloaded customers.csv".
- **Events waiting:** events in Kafka that the processor has not handled yet. This is the length of the queue.
- **Partition:** Kafka splits the queue into 4 lanes, called partitions. Each lane is handled by one thread.
- **Link:** the connection "this file came from that file".
- **Linking note:** a small to-do entry in the database. It says "find out where this item came from". Background workers handle the notes just after an event is saved.
- **Dead letter:** a message that can never be processed. It is put aside in a separate list, so it does not block the others.
- **Duplicate:** an event that arrives a second time. The system sees that it already has this event ID and ignores it.

---

## 3. How I tested

### Three ways to break something

| Method | What I did | What it is like in real life |
|---|---|---|
| **Stop** | `docker compose stop`. The service is asked to finish, then it ends | A planned restart or an update |
| **Kill** | `kill -9` on the process. It ends at once and cannot save anything. Docker starts it again by itself | A crash |
| **Freeze** | `docker compose pause`. The process still exists and its connections stay open, but it never answers | An overloaded or hanging server |

**Freezing is the hardest case.** When a service is dead, you get an error at once. When it is frozen, you wait and do not know whether an answer will come.

### How I decided whether a test passed

It was not enough that the services came back. I checked:

- Is **every** event stored? (Nothing lost.)
- Is each one stored **once**? (Nothing doubled.)
- Did any good event end up as a dead letter by mistake?
- Did exactly the right alerts fire, and did they go away afterwards?

**The final count:** after scenarios 1 to 17, I compared every log file with the database. The log files contained **3,504 events. All 3,504 were stored, each exactly once.** This includes the events that were waiting, repeated or deleted during the failures.

### Where the numbers come from

- Everything ran on **one cloud machine with 4 CPU cores and 16 GB of memory**, with generated data. There was no real AWS and no real AI provider.
- For section 4, I ran every scenario again on 30 December with a recorder. It noted each stop, kill and freeze to the second, and I read the rest from Prometheus. **Times from the monitoring can be off by about 5 seconds**, because it reads the numbers every 5 seconds.
- Sections 5 to 7 are from 29 December, unless they say something else.

### Which version was tested

On 30 December, the project learned to compare files by their content, and reading a file moved out of the queue to workers of its own. This changes speed and memory, but not the way in which events are saved.

| Part of this document | Version |
|---|---|
| Scenarios 1 to 17 | Before that change, with the times that I recorded then. Automatic tests repeat all these kinds of failures on the current version, and they pass |
| Scenarios 18 and 19, "Large files and memory", and load test 8 | Current version |
| The other load tests, and section 7 | Before that change. Use them to compare, not as today's speed |

---

## 4. Failure tests, one by one

### Overview

| # | What I broke | For how long | Lost events | First alert after |
|---|---|---|---|---|
| 1 | Processor stopped | 103 s | 0 | 70 s |
| 2 | Processor killed during a burst of 1,500 files | about 10 s | 0 | no alert, back too quickly |
| 3 | Processor killed 3 times in 20 seconds | a few seconds each | 0 | 16 s after the third |
| 4 | Processor killed twice while it was making links | about 10 s each | 0 | no alert, back too quickly |
| 5 | Postgres frozen | 98 s | 0 | 47 s |
| 6 | Postgres stopped | 30 s | 0 | no alert, too short |
| 7 | Postgres killed | 1 s | 0 | no alert, too short |
| 8 | Kafka stopped | 82 s | 0 | 21 s |
| 9 | Kafka killed, then stopped | about 19 s | 0 | 32 s |
| 10 | Kafka deleted 40 events that nobody had processed | - | 40, saved after a later restart of the connector | within 15 s |
| 11 | Gateway and connector stopped | 73 s | 0 | 65 s |
| 12 | Connector killed | 1 s | 0 | no alert, too short |
| 13 | A message that makes no sense | - | 0 | the alert was still on from an earlier scenario |
| 14 | A bad message that cannot be put aside | about 65 s | 0 | about 65 s |
| 15 | A file that cannot be read | a few seconds | 0 | no alert, too short |
| 16 | Five small problems at the same time | 5 min 25 s | 0 | within 15 s |
| 17 | Every container deleted and created again | about 20 s | 0 | the monitoring itself was down too |
| 18 | Ten malicious files at once | about 2 min | 0 | no alert, the other files were not delayed |
| 19 | What the workers read cannot be saved | 190 s | 0 | about 3 min |

Before breaking anything, I also checked that a **healthy** system is quiet. I sent 30 files and 3 prompts. The monitoring counted exactly 33 new events, the queue was empty, every chart had data, and no alert fired.

---

### The processor

#### Scenario 1: the processor is stopped for 103 seconds

**What I did:** I stopped the processor and then uploaded 40 files. After 103 seconds, I started it again.

| Time after the stop | What the monitoring showed |
|---|---|
| 5 s | 40 events waiting |
| 70 s | Alert **ProcessorDown** |
| 95 s | Alert **ProcessingStopped**, for all 4 partitions |
| 103 s | I started the processor again |
| 115 s | 0 events waiting, all alerts gone |

**Why it worked:** the connector does not talk to the processor. It puts events into Kafka, and they simply wait there. The processor remembers its position in the queue and continues from there.

#### Scenario 2: the processor is killed in the middle of a burst

**What I did:** I sent 1,500 files at once. When a few of them were saved, I killed the processor. Docker started it again by itself.

**What the monitoring showed:** 1,250 events were waiting just after the kill. About 15 seconds later there were none.

**Result:** all 1,500 files were stored once, each with its alert, within 16 seconds including the crash.

**The interesting number is 17.** The processor had already saved 17 events, but had not yet told Kafka that they were done. So Kafka delivered them again, and the processor ignored them because it already knew their IDs. This is the main idea of the whole design: *after a crash, events may be repeated, but never lost, and repeating does no harm.*

#### Scenario 3: the processor crashes again and again

**What I did:** I killed the processor 3 times, 10 seconds apart. Docker restarted it each time.

**Why this needs its own alert:** each crash was so short that ProcessorDown never fired. If you only check "is it running?", the answer is nearly always yes.

**What the monitoring showed:** alert **ServiceKeepsRestarting**, 16 seconds after the third crash.

#### Scenario 4: the processor is killed twice while it is making links

**What I did:** I created 400 pairs of files. In each pair, Yash downloads a file and uploads a slightly changed copy, so there must be exactly 400 links. I sent the events in the wrong order to make it harder. Then I killed the processor at two moments when only some links existed.

**What the monitoring showed:** the queue went from 1,180 to 580, 220 and then 0 in about 30 seconds, in spite of the two crashes. At one moment 864 linking notes were waiting. Five seconds later there were none.

**Result:** all 400 links were there. A note is deleted only together with the link it leads to. After a crash, the note is still there, and a worker does it again.

---

### The database

#### Scenario 5: Postgres is frozen for 98 seconds

**What I did:** I froze Postgres and uploaded 40 files. After 98 seconds, I let it continue.

| Time after the freeze | What the monitoring showed |
|---|---|
| 2 s | 40 events waiting |
| 12 s | The database is marked as "not answering" |
| 17 to 97 s | Up to 7 threads wait for a database connection |
| 47 s | Alert **DatabaseDown** |
| 98 s | I unfroze Postgres |
| 102 s | 0 events waiting. Alert **ProcessingStopped** appeared briefly and went away |

**Result:** all 40 files were stored within about 5 seconds after Postgres was back.

**A detail I checked on purpose:** while the database was frozen, the dashboard showed "unknown" for the numbers that come from the database. It did not go on showing the last good number. An old number that looks real is worse than no number.

#### Scenario 6: Postgres is stopped for 30 seconds

**What I did:** I stopped Postgres, uploaded 20 files and sent one AI prompt. After 30 seconds, I started it again.

**What happened:**
- The AI prompt was **answered normally** while the database was down. The gateway needs only Kafka.
- 21 events waited in the queue.
- They were all stored 12 seconds after Postgres was back.
- No good event became a dead letter. This was the main point: the processor must understand "the database is down" and wait. It must not think "this event is bad" and throw it away.

#### Scenario 7: Postgres is killed

**What I did:** I sent 200 files, killed Postgres at once, and sent 20 more.

**What happened:** Docker had Postgres back after 1 second. 145 events were waiting at that moment, and none 5 seconds later. All 220 were stored once.

---

### Kafka

#### Scenario 8: Kafka is stopped for 82 seconds

**What I did:** I stopped Kafka, uploaded 5 files, and sent one AI prompt.

| Time after the stop | What happened |
|---|---|
| after some seconds | The prompt was **refused** with error 503. Nothing was sent to the AI |
| 21 s | Alert **PromptsRefused** |
| 61 s | Alert **KafkaDown** |
| 82 s | I started Kafka again |
| 86 s | Alert **ConnectorStuck**. The connector had tried 6 times to deliver its files |
| 101 s | All 5 files processed |

**Why the prompt is refused:** a security tool must not let a prompt through if it cannot record it. This is called "fail closed".

**One weakness you can see here:** ConnectorStuck appeared only when Kafka was already back. It needs more than a minute, so it is useful for long problems, not for short ones.

#### Scenario 9: nothing may reach the AI while Kafka is down

**What I did:** I killed Kafka, and then stopped it, so it was away for about 19 seconds. I sent a prompt with a secret marker text in it. Then I started Kafka again and looked at everything the (fake) AI provider had received.

**Result:** the prompt got a 503, and the marker text **never** reached the AI. The 20 files that I uploaded during the outage were stored about 20 seconds after Kafka was started.

#### Scenario 10: Kafka deletes events before they are processed

**Why this can happen:** Kafka keeps events for 7 days. If the processor is down longer than that, Kafka deletes events that nobody has seen.

**What I did:** I did not wait for 7 days. I stopped the processor, uploaded 40 files, and told Kafka to delete everything in the queue. Then I started the processor again.

**What the monitoring showed:** 40 events waiting, then "40 events lost". Alert **EventsLost** fired within 15 seconds after the processor was stopped. It stays for a day on purpose, because the processor itself continues without any error, as if nothing had happened.

**The 40 files came back, but only by luck.** The connector does not notice such a loss. It keeps a list of the files it has sent, and a file is "done" as soon as Kafka confirms it. It never asks again. But the list is only in memory. About a minute later, in another scenario, the connector was restarted. Its list was empty, so it sent all its log files again. The processor saved the 40 missing events and ignored all the others as duplicates.

So a lost S3 event can be repaired, but a person has to do it: when EventsLost fires, run `docker compose restart s3-connector`.

**This does not work for AI prompts.** The gateway keeps no copy, so a prompt record that Kafka deletes is gone.

---

### The connector and the gateway

#### Scenario 11: both are stopped for 73 seconds

**What the monitoring showed:** alert **ServiceDown** after 65 seconds. It named both services correctly.

**After the restart:** the connector does not remember which files it has already sent, so it sent all of them again. That was 439 events. The processor ignored all 439 as duplicates.

#### Scenario 12: the connector is killed

**What I did:** I let it send 20 files, killed it, and added one more file.

**Result:** Docker restarted it after 1 second. It sent everything again, and the processor ignored 1,975 duplicates. The new file was stored, and nothing was stored twice.

---

### Bad data

#### Scenario 13: a message that makes no sense

**What I did:** I put the text "not json" into the queue, followed by a good file.

**Result:** the bad message became a dead letter, and the good file was stored normally. Then I ran the "replay" tool, which sends dead letters to the queue again. A good message in that list was processed. The bad one came back to the list, and the tool still ended correctly.

#### Scenario 14: one bad message blocks a lane, and everything looks healthy

This is my favourite scenario, because **no service is down**.

**What I did:** I sent a bad message, but I also made sure that it could not be put aside. (I set the size limit of the dead-letter list to 10 bytes.) So the processor tried the same message again and again. Then I uploaded 40 files.

**What the monitoring showed:**

- 24 files were processed at once, because they were in the other 3 partitions.
- 17 events were stuck: the bad message and 16 good files behind it.
- Docker reported the processor as **"healthy"** the whole time.
- After about 65 seconds, alert **ProcessingStopped** fired, for exactly one partition.

**After I removed the limit:** the bad message was put aside, and the 16 files behind it were stored at once.

**The lesson:** "is the service running?" is the wrong question. The right question is "is the work moving forward?"

#### Scenario 15: a file cannot be read

**What I did:** the log said that a file with 50 PANs was uploaded to a public bucket, but I had removed the file. Yash also "downloaded" it and uploaded a copy.

**What happened:**
1. The upload was stored, with the note "scan failed". There was no alert and no link yet, because the system did not know what was in the file.
2. I put the file back.
3. A few seconds later, the system tried again by itself. The missing alert **and** the missing link appeared.

---

### Everything at once

#### Scenario 16: five small problems at the same time

**What I did:** all of this, within a few seconds:

| Problem | Alert | Fired after |
|---|---|---|
| A log file that contains nonsense | **LogsNotUnderstood** | within 15 s |
| A message that contains nonsense | **NewDeadLetter** | within 15 s |
| The AI provider is stopped (for 5 min 25 s) | **ProviderFailing** | 13 s |
| A file that cannot be read | **FilesCannotBeScanned** | about 2 min |
| The links table is locked, so no link can be saved (for about 3 min) | **LinkingBehind** | about 3 min |

**Why some alerts take minutes:** they wait on purpose. A file that is missing for 10 seconds is normal, and nobody should be woken up for it.

**What the monitoring showed for the blocked links:** 5 notes waiting. The age of the oldest one grew steadily, second by second, to about 3 minutes. After I removed the lock, all 5 were done within 5 seconds.

**One slow part:** the unreadable file was scanned only about 2 minutes after I had repaired it. The system tries less and less often: after 5 seconds, 10, 20, 40, 80, and so on, up to one hour.

#### Scenario 17: every container is deleted and created again

**What I did:** I removed all containers and started new ones, as in a complete update. The data is kept outside the containers.

**What happened:** the system was away for about 20 seconds. The connector sent all 2,285 old events again, and the processor ignored all of them within about 10 seconds. The old data was still there, and a new file was stored normally.

### Reading files

These two scenarios are from 30 and 31 December, on the current version. Since then, four workers read the files, each with a separate process that can be stopped.

#### Scenario 18: ten malicious files at once

**What I did:** files come from anybody, so I uploaded ten that are made to do harm, all at the same time. Behind them came 50 ordinary files.

| Some of the files | Why it is dangerous |
|---|---|
| 1.6 MB that unpack to 300 MB | It fills the memory |
| 70 KB of accents on one single letter | Sorting them correctly keeps a program busy for hours |
| A sign that becomes 18 letters when the text is cleaned | The text grows after its size was checked |
| Twelve zip files inside each other | A program that opens them all may never come back |

**What happened:**

- All 50 ordinary files were read and had their alerts after **11 seconds**.
- The slow files were stopped after 30 seconds each, tried three times, and then only their hash was used. That was done after 111 seconds.
- The processor did not crash, and used 0.4 GB afterwards.

#### Scenario 19: files are read, but the result cannot be saved

**What I did:** I locked the table for the findings, and uploaded 5 files. So the events could be saved, but nothing about the content of the files.

| Time after the upload | What the monitoring showed |
|---|---|
| 5 s | 0 events waiting in the queue, but 5 files waiting |
| 185 s | Alert **ScanningBehind** |
| 190 s | I had removed the lock. All 5 files were done, and the alert was gone a few seconds later |

**Why this needs its own alert:** the queue in Kafka was empty the whole time, so ProcessingStopped had no reason to fire. But without the content there is no alert for a sensitive file, and no link to its source.

---

## 5. Harder experiments on the older version

On 29 December, before I built the new linking design and the monitoring, a separate review broke the system in ways that the tests above do not cover. **These results are from the older version.** The last column says what is different today.

| What was done | What happened | Today |
|---|---|---|
| Postgres frozen for **312 seconds** | The processor waited 300 seconds before it tried again. Then all 50 events were stored | Same waiting time |
| Kafka frozen for 32 seconds, with 300 prompts at once | All 300 were refused. None reached the AI | Same design |
| AI provider frozen, 500 prompts at once | Each caller waited 60 seconds and then got an error. Blocked prompts were still answered in 2 milliseconds | Same design |
| Postgres's disk completely full | The processor waited and tried again. Nothing was lost | Same design |
| Two processors, one of them frozen | The other one took over after about 12 seconds. All 3,000 events were stored once | Same mechanism |
| A file that never finishes loading | **All processing stopped**, also after a restart | Fixed. Separate workers read the files. A download is stopped when nothing arrives for 60 seconds, and reading the text after 30 seconds |
| 20,000 small log files, then a connector restart | It needed almost **6 minutes** before it read a new file | **Still open** |
| Very large prompts in the Activity list | One page was 149 MB, and the processor **ran out of memory** | **Still open** |
| 200 prompts at the same time | **32% failed** | Fixed, see section 6 |

### Large files and memory

I gave the system 8 very large files. It reads 4 at a time.

**Before files were compared by their content**, with 8 files of almost 10 MB and 890,000 PANs in each:

| Memory for the processor | Result |
|---|---|
| 700 MB for Java | It crashed and restarted **9 times** in under 3 minutes, and finished no file |
| 1 GB for Java | All 8 files were read |
| A container with 2 GB | All 8 files in 122 seconds, no crash |

**The current version**, with 8 files of 9 to 45 MB: two with 880,000 PANs, the others with long texts and tables:

| Memory for the container | Result |
|---|---|
| 1.5 GB | One crash. The processor continued by itself and still read all 8 files, in 130 seconds |
| 2 GB | All 8 files in about 75 seconds, with at most 1.8 GB. No crash |

This is why the README says to give Docker at least 4 GB.

---

## 6. Load tests

### How I created the load

I wrote a small load generator. It behaves like many people using S3 at the same time:

- 500 different people
- Of 10 events: 4 uploads, 1 copy and 5 downloads
- 4 PANs in each file, unless I say otherwise

It writes real files and log files, so the events go through the real connector, Kafka and processor.

### How I measured the highest speed

1. Stop the processor.
2. Fill the queue with thousands of events, up to 24,000.
3. Start the processor and measure how fast the queue gets empty.

This shows what the processor can do at most, because there is always enough work waiting.

**Tests 1 to 7 are from the version before files were compared by their content.** Test 8 shows what that comparison costs.

**Please use these numbers only to compare.** The load generator, Kafka, Postgres and the processor all shared the same 4 cores. A real server would give other numbers.

### Test 1: do more threads help?

| Threads | Events saved per second |
|---|---|
| 1 | 309 |
| 2 | 467 |
| 4 | 698 and 715 (two runs) |
| 8 | 671 |
| 16 | 708 and 806 (two runs) |

**What it means:** up to 4 threads, it gets faster. After that, more threads bring almost nothing. Postgres itself showed why: its sessions were waiting for each other to write to the disk.

### Test 2: do more processors help?

Here, each processor got only half a CPU core, as if it ran on its own small machine.

| Processors | Events saved per second |
|---|---|
| 1 | 146 |
| 2 | 299 |
| 3 | 428 |

**What it means:** two processors are twice as fast, and three are almost three times as fast. So the design scales well **as long as the processor is the limit**.

I also checked that the work is shared fairly. With 3 processors and 6,000 events, they handled 1,912, 2,085 and 2,003.

### Test 3: how much does Postgres matter?

| CPU for Postgres | Events saved per second |
|---|---|
| Half a core | 207 |
| 1 core | 467 |
| 2 cores | 637 |

**What it means:** a small database slows everything down, however many processors you have.

### Test 4: files with many PANs

| PANs in each file | Events saved per second |
|---|---|
| 4 | 493 |
| 100 | 326 |
| 1,000 | 86 |

**What it means:** for each PAN, the system stores a fingerprint, which is a kind of coded copy. Storing 1,000 fingerprints takes 144 milliseconds, and nearly all the time goes there.

### Test 5: everybody uses the same file

I sent 8,000 events, and 90% of them were about one single file.

| | Before my fix | After |
|---|---|---|
| Finding what one new version affects | 679 ms | 13 ms |
| Did the links catch up? | No. I stopped it after several minutes, with 341,000 notes waiting | Yes, 5 seconds after the last event |

After the fix, it saved 246 and 297 events per second in two runs. With evenly spread events it was 472 and 663. One busy file is slower because all its events are in the same partition, so only one thread can work on them.

### Test 6: AI prompts through the gateway

I sent 3,000 prompts per second for 12 seconds, so 36,000 prompts.

| | Before my fix | After |
|---|---|---|
| Failed prompts | 3,805 (more than 10%) | **0** |
| Prompts per second that it really handled | 1,020 | 2,999 |
| 95 of 100 answers were faster than | 724 ms | 38 ms |

**The reason:** the gateway opened a new network connection for almost every prompt, until the machine had no free ones left. Now it keeps connections open and uses them again.

### Test 7: many people look at the web UI

I first filled the database with **1 million events and 500,000 files**. Then I sent 400 events per second, while several "people" kept their pages open.

| Open pages | Events waiting | 95 of 100 events were saved within |
|---|---|---|
| 3 | 186 | 0.5 s |
| 12 | 1,180 | 7.7 s |

With this much data, one request for the Files page takes about 1.5 seconds, and the Activity page about 1 second. **So people who only look at the UI can slow down the processing. This is still open.**

### Test 8: what does comparing content cost?

I ran the version before the change and the current one directly after each other, until every file was read and every link was made:

| Files | Before | Now |
|---|---|---|
| Very small, with 4 PANs | 436 events per second | 292 |
| About one page of text | 455, without comparing the text | 235, with the comparison |

**What it means:** each upload needs one more write to the database, and a second program reads the file. That is the price for recognising edited files, and for a slow or broken file no longer stopping the others. The results differ by up to a fifth from one run to the next.

### Which part is the bottleneck, and when?

| Situation | The bottleneck | Why |
|---|---|---|
| Normal, many small files | **Postgres** | Each event is one separate write to the disk |
| Files with very many PANs | **Postgres** | It has to store thousands of fingerprints |
| Files with much text, or too little CPU for the processors | **Processor** | Reading and comparing text needs CPU |
| One very busy file or person | **One Kafka partition** | Only one thread can work on it |
| Many open pages and much data | **Postgres** | Slow list queries |

### What would make it faster?

I tried the two most promising ideas in a quick prototype. **They are not in the product yet.**

| Idea | Now | Prototype |
|---|---|---|
| Save 50 events with one write, instead of one by one | about 790 per second | **about 1,220 per second** |
| Spread events evenly over the partitions: prompts of one account | 641 per second | 927 per second |
| The same, with one very busy file | 297 per second | 400 per second |

I also tried two ideas that brought **nothing**, and dropped them: not waiting for Kafka's answer, and letting Postgres collect several writes. Measuring first saved me from building them.

---

## 7. Overload and failures together

This was the hardest test. **Two processors got 1,500 events per second for 4 minutes.** That is about 1.5 times what they could do. In the middle, I killed one processor, and later Postgres.

| Time | What happened | Arriving per second | Processed per second | Events waiting | Linking notes waiting |
|---|---|---|---|---|---|
| 40 s | Overload | 1,500 | 872 | 27,509 | 13,907 |
| 60 s | **I killed one processor** | 1,500 | 1,026 | 36,808 | 33,355 |
| 91 s | One processor alone. Then I started the other again | 1,500 | 1,086 | 50,144 | 61,044 |
| 116 s | Both are back. **I killed Postgres** and started it again after 8 seconds | 1,500 | 615 | 71,084 | 78,158 |
| 150 s | Postgres is back | 1,500 | 726 | 100,548 | 90,752 |
| 240 s | **The load ends** | 1,500 | 1,070 | 138,921 | 170,876 |
| 382 s | The queue is empty | 0 | - | **0** | still working |
| 755 s | The last link is made | 0 | - | 0 | **0** |

**Results**

- 360,000 events were sent, and **360,000 were stored**.
- No good event became a dead letter.
- The queue was empty 142 seconds after the load ended.
- The links needed about 6 more minutes.

**What I learned from the numbers**

- **One processor was as fast as two** (1,086 and 1,026 per second). On one shared machine, Postgres and the CPU were the limit, not the number of processors. This is the same result as in tests 1 to 3.
- **Events were saved late during the overload.** In the first 90 seconds, 95 of 100 were saved within 30 seconds. After the Postgres crash, some waited between 1 and 5 minutes. In this situation, that is correct: late is better than lost.
- **Alert LinkingBehind fired** and stayed until the links caught up.
- **Alert ProcessingTooSlow did not fire.** It appears only when the queue would need more than 5 minutes to become empty. Here it needed 142 seconds.

---

## 8. What the tests found, and what I fixed

| Problem | How I noticed it | Before | After |
|---|---|---|---|
| Uploads get slower as data grows | Review with 223,000 stored events | 3 to 4 uploads per second | about 1,000 per second |
| One busy account blocks everybody | One account with 700 uploads and 700 downloads | Not finished after 4 minutes | All linked in 5 seconds |
| One very busy file | Load test 5 | Never caught up | Catches up in seconds |
| Far too many linking notes in an overload | Section 7, first attempt | **6.6 million** notes | At most one waiting note for each item |
| The gateway fails under load | Load test 6 | More than 10% failed | 0 failed |
| A stopped Kafka raised no reliable alert | Scenario 8, first attempt, and a review | No alert in 5 minutes | Alert after 61 seconds |
| Nobody could see that work had stopped | First review | Health check said "UP" in 4 stuck situations | 17 alerts and a dashboard |
| One file that cannot be read stops everything | Section 5 | All processing stopped | Workers of their own, with limits for time and memory |
| Text that grows, or takes hours to clean | Review of the current version | Could crash the processor again and again | Cleaned in the separate process, tried at most three times |
| Large files need too much memory | I repeated the memory test after a later change | One crash with 2 GB | No crash, at most 1.8 GB |

**How I know that the fixes did not break the links:** I let the original version and the new version process the same 21,000 random events. While the new version worked, two processors ran and I killed one of them. All **5,188 links** and all 719 deleted file versions were identical.

**How I know that the tests can find mistakes:** I removed safety measures from a copy of the code, one at a time. At first, a few removals were not noticed, so I added the missing tests. Now each one makes a test fail.

**My tests had mistakes too.** Several times, a test failed although the system was fine. Three examples:

- Scenario 16 uploaded its files a fraction of a second before its own database lock was ready. When I repeated it 45 times, it went wrong 18 times.
- On GitHub's slower machine, a test asked for the length of the queue before the monitoring knew it. After a fresh start, that takes about 15 seconds.
- When the processor is stopped, two alerts are correct. The test expected them in a fixed order, but on an idle system the other one can be first.

I corrected each test after I had found the reason. A test that fails "sometimes" always has a reason, and it is worth finding.

---

## 9. What is still weak or not tested

**Known weaknesses**

- **Open UI pages** slow down the processing when there is much data, and very large prompts can make the processor run out of memory.
- **After a restart, the connector sends everything again.** This does no harm, but with many files it takes minutes.
- **Prompt records have no second copy.** If Kafka loses them, they are gone.
- **Files whose text we cannot read** (images, scans, files with a password, more than 50 MB, or stopped because they were too slow) raise no alert, even in a public bucket.
- **Alerts are only shown on a page.** Nobody gets an e-mail or a message.

**Not tested**

- Real AWS, a real AI provider, Mac and Windows.
- More than one Kafka or Postgres server. Today there is one of each. If its disk breaks, the data is lost.
- A power failure of the whole machine, or a broken network between the services.
- Load over hours or days. The longest load test took about 13 minutes, including the time to catch up.
- **ProcessingTooSlow has never fired in a real run.** I tested it only with made-up numbers. The other 16 alerts have all fired for a real failure.

---

## 10. Try it yourself

Start the system, and open the dashboard at http://localhost:3001:

```bash
docker compose up -d --build --wait
```

**Experiment 1: watch the queue grow and empty (5 minutes)**

```bash
docker compose stop processor
```

```bash
docker compose exec simulator simulator load s3 -rate 200 -seconds 150
```

This command runs for 150 seconds. Watch the dashboard in the meantime. The alerts appear after about a minute. When the command has ended, start the processor again, and watch the queue go down:

```bash
docker compose start processor
```

About 30,000 events are then waiting at the highest point. In a shorter run on the current version, with 12,000 events, the queue was empty half a minute after the restart.

**Experiment 2: freeze the database**

```bash
docker compose pause postgres
```

Wait for one minute, look at the dashboard, and then:

```bash
docker compose unpause postgres
```

**Run the scenarios of section 4 automatically.** The first command causes failures and checks the alerts (about 22 minutes). The second one checks that crashes lose nothing (about 9 minutes):

```bash
make monitoring
```

```bash
make failures
```
