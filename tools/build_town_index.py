"""Build the offline town index from GeoNames cities500.zip and admin1CodesASCII.txt."""
import gzip
import shutil
import sqlite3
import sys
import tempfile
import unicodedata
import zipfile
from pathlib import Path


def key(text):
    return "".join(c for c in unicodedata.normalize("NFKD", text.lower()) if c.isalnum())


def build(cities, regions, output):
    areas = dict(line.split("\t")[:2] for line in Path(regions).read_text("utf-8").splitlines())
    with tempfile.TemporaryDirectory() as directory:
        database = Path(directory) / "towns.db"
        db = sqlite3.connect(database)
        db.execute("CREATE TABLE town (id INTEGER PRIMARY KEY, name TEXT, region TEXT, country TEXT, lat REAL, lon REAL, population INTEGER)")
        db.execute("CREATE TABLE spelling (key TEXT, town_id INTEGER, PRIMARY KEY(key, town_id)) WITHOUT ROWID")
        with zipfile.ZipFile(cities) as archive, archive.open("cities500.txt") as rows:
            for row in rows:
                fields = row.decode("utf-8").rstrip("\r\n").split("\t")
                town_id, name, ascii_name = fields[:3]
                if fields[6] != "P":
                    continue
                region = areas.get(fields[8] + "." + fields[10], "")
                db.execute("INSERT INTO town VALUES(?,?,?,?,?,?,?)",
                           (town_id, name, region, fields[8], fields[4], fields[5], fields[14] or 0))
                spellings = {key(s) for s in (name, ascii_name)}
                db.executemany("INSERT INTO spelling VALUES(?,?)", [(s, town_id) for s in spellings if s])
        for field in ("substr(key,1,2)", "substr(key,-2)"):
            index = "prefix" if "1,2" in field else "suffix"
            db.execute(f"CREATE INDEX {index} ON spelling({field},length(key))")
        db.commit()
        db.close()
        Path(output).parent.mkdir(parents=True, exist_ok=True)
        with database.open("rb") as source, open(output, "wb") as target:
            with gzip.GzipFile(filename="", fileobj=target, mode="wb", mtime=0) as packed:
                shutil.copyfileobj(source, packed)


if __name__ == "__main__":
    build(*sys.argv[1:])
