"""Makes the sample files in this folder. Needs LibreOffice, ffmpeg, and: pip install openpyxl python-docx python-pptx pillow

All names, addresses and amounts are invented. The files are stored in the repository, because LibreOffice
writes slightly different bytes each time.
"""
import csv, gzip, json, pathlib, random, shutil, subprocess, tempfile, zipfile
import docx, openpyxl, PIL.Image, PIL.ImageDraw, pptx

HERE = pathlib.Path(__file__).parent
random.seed(7)

REPORT = """Customer data policy

This policy explains how our offices store, share and delete customer data. It applies to every employee, and to every partner who works with our systems.

Storage. Customer data is stored in the Mumbai office and checked every month. A second copy is kept in the Pune data centre. Only the finance team and the support team may open these folders, and every access is written to a log. Laptops must be encrypted, and no customer file may stay on a laptop for longer than two working days.

Sharing. Every export must be approved by the head of finance. A copy of each approval is kept for seven years. Files may be sent to a partner only through the secure portal, never by e-mail. The partner must delete the file after thirty days and confirm this in writing.

Deletion. When a customer closes an account, all personal details are removed within ninety days. Invoices are an exception, because the tax office can ask for them for eight years. The support team checks the list of closed accounts on the first Monday of each month.

Incidents. If a file was sent to the wrong person, tell the security team within one hour. Do not try to solve the problem alone, and do not delete any messages. The security team decides who must be informed, and writes a short report within five days.

Training. New employees read this policy in their first week. Everybody repeats the online course once a year. Questions about this policy go to the security team."""
EDITED = REPORT.replace("Mumbai", "Chennai").replace("thirty days", "sixty days").replace(
    "Training. New employees", "Audits. An external company checks these rules every spring and publishes a summary.\n\nTraining. New employees")
OTHER = """Annual team trip

The annual trip goes to Goa this year. We leave on the second Friday of December and come back on Sunday evening. Please book your train ticket before the end of October, and send the bill to the travel desk.

Rooms. Two people share a room. Tell us until Monday with whom you would like to share. The hotel has a pool, a small gym and a garden, and breakfast starts at half past seven. Lunch on Saturday is at the beach.

Programme. On Friday evening there is a dinner with music. On Saturday morning you can choose between a boat tour, a cooking class and a walk through the old town. The afternoon is free. On Sunday we visit the spice market before we leave.

Food. Write to the travel desk if you do not eat meat or fish, or if you have an allergy. Bring a light jacket, good shoes and something against the sun."""

FIRST = "Asha Ravi Meera Arjun Kavya Rohan Priya Vikram Anita Sanjay Divya Nikhil Pooja Rahul Sneha Karan".split()
LAST = "Sharma Iyer Khan Patel Reddy Das Mehta Nair Joshi Rao Gupta Singh Bose Menon Kulkarni Shah".split()
CITIES = "Mumbai Pune Delhi Chennai Kolkata Jaipur Kochi Surat Indore Nagpur".split()
HEADER = ["id", "name", "city", "email", "amount"]


def customers(first_id, count):
    rows = []
    for i in range(first_id, first_id + count):
        a, b = random.choice(FIRST), random.choice(LAST)
        rows.append([i, f"{a} {b}", random.choice(CITIES), f"{a}.{b}{random.randint(10, 999)}@example.com".lower(), random.randint(1000, 99999)])
    return rows


def write_docx(name, text):
    document = docx.Document()
    title, *paragraphs = text.split("\n\n")
    document.add_heading(title)
    for paragraph in paragraphs:
        document.add_paragraph(paragraph)
    document.save(name)


def write_xlsx(name, rows):
    book = openpyxl.Workbook()
    for row in rows:
        book.active.append(row)
    # Wide enough for the values, and narrow enough for one page. Otherwise the PDF cuts off or separates them.
    for column in "ABCDE":
        book.active.column_dimensions[column].width = max(len(str(cell.value or "")) for cell in book.active[column]) + 1
    book.save(name)


def convert(source, target, format=None):
    """Lets LibreOffice save a file in another format."""
    with tempfile.TemporaryDirectory() as folder:
        extension = target.rsplit(".", 1)[1]
        subprocess.run(["soffice", "--headless", "--convert-to", format or extension, "--outdir", folder, source], check=True, capture_output=True)
        shutil.move(pathlib.Path(folder) / f"{pathlib.Path(source).stem}.{extension}", target)


def main():
    pathlib.Path("report.txt").write_text(REPORT)
    write_docx("report.docx", REPORT)
    write_docx("report-edited.docx", EDITED)
    write_docx("other.docx", OTHER)
    for extension in ("doc", "odt", "rtf", "html", "pdf"):
        convert("report.docx", f"report.{extension}")
    convert("report-edited.docx", "report-edited.pdf")
    convert("report.docx", "locked.pdf", 'pdf:writer_pdf_Export:{"EncryptFile":{"type":"boolean","value":"true"},"DocumentOpenPassword":{"type":"string","value":"secret"}}')

    rows = customers(1, 60)
    write_xlsx("customers.xlsx", [HEADER] + rows)
    write_xlsx("customers-other.xlsx", [HEADER] + customers(501, 60))
    # Some amounts are new, two customers are gone, one column is gone, and the columns and rows have another order.
    changed = [[r[3], r[1], r[4] + (500 if r[0] % 10 == 0 else 0), r[0]] for r in rows if r[0] not in (7, 8)]
    random.shuffle(changed)
    write_xlsx("customers-edited.xlsx", [["email", "name", "amount", "id"]] + changed)
    for extension in ("xls", "ods", "pdf"):
        convert("customers.xlsx", f"customers.{extension}")
    for name, delimiter in (("customers.csv", ","), ("customers-semicolon.csv", ";"), ("customers.tsv", "\t")):
        with open(name, "w", newline="") as file:
            csv.writer(file, delimiter=delimiter).writerows([HEADER] + rows)
    pathlib.Path("customers.json").write_text(json.dumps([dict(zip(HEADER, row)) for row in rows], indent=1))
    pathlib.Path("customers.xml").write_text("<customers>\n" + "\n".join(
        "  <customer>" + "".join(f"<{h}>{v}</{h}>" for h, v in zip(HEADER, row)) + "</customer>" for row in rows) + "\n</customers>\n")
    pathlib.Path("customers.csv.gz").write_bytes(gzip.compress(pathlib.Path("customers.csv").read_bytes(), mtime=0))

    # A presentation, made from the report's outline.
    slides = pptx.Presentation()
    for paragraph in REPORT.split("\n\n")[1:]:
        slide = slides.slides.add_slide(slides.slide_layouts[1])
        slide.shapes.title.text = paragraph.split(".")[0]
        slide.placeholders[1].text = paragraph
    slides.save("slides.pptx")
    for extension in ("ppt", "odp", "pdf"):
        convert("slides.pptx", f"slides.{extension}")

    # Files whose text cannot be read.
    image = PIL.Image.new("L", (800, 300), 255)
    PIL.ImageDraw.Draw(image).multiline_text((20, 20), REPORT[:200], fill=0)
    image.save("scan.png", optimize=True)
    image.save("scan.pdf")
    subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-f", "lavfi", "-i", "sine=duration=1", "-metadata", "title=" + REPORT[:400].replace("\n", " "), "-b:a", "8k", "tone.mp3"], check=True)
    pathlib.Path("damaged.pdf").write_bytes(b"%PDF-1.7\n" + bytes(range(256)) * 4)

    with zipfile.ZipFile("mixed.zip", "w", zipfile.ZIP_DEFLATED) as archive:
        for name in ("tone.mp3", "report.docx", "customers.csv", "damaged.pdf"):
            archive.write(name)


if __name__ == "__main__":
    import os
    os.chdir(HERE)
    main()
