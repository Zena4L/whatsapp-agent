#!/usr/bin/env python3
"""Builds src/main/resources/geo/gh-places.tsv from the GeoNames Ghana dump (P D.1).

Usage:
  curl -LO https://download.geonames.org/export/dump/GH.zip && unzip GH.zip GH.txt
  python3 -I scripts/build-gh-places.py GH.txt src/main/resources/geo/gh-places.tsv

GeoNames data is CC-BY 4.0 (https://www.geonames.org); see src/main/resources/geo/README.md.
Output columns (tab-separated, no header): name, region, latitude, longitude, population, alternate names (|-separated).
"""
import sys
import unicodedata

# GeoNames admin1 codes for Ghana -> the 16 regions (admin1CodesASCII.txt, 2019 regions included).
REGIONS = {
    "01": "Greater Accra", "02": "Ashanti", "04": "Central", "05": "Eastern", "06": "Northern",
    "08": "Volta", "09": "Western", "10": "Upper East", "11": "Upper West", "12": "Ahafo",
    "13": "Bono", "14": "Bono East", "15": "North East", "16": "Oti", "17": "Savannah", "18": "Western North",
}
# Populated places, districts, localities and a few landmarks people give as a delivery place.
KEEP = {("A", "ADM2"), ("L", "LCTY"), ("S", "AIRP"), ("S", "UNIV"), ("S", "STDM"), ("S", "HSP"), ("S", "MKT"), ("S", "MALL")}
ALLOWED = set(" '-.()")


def latin(name: str) -> bool:
    return all(c.isdigit() or c in ALLOWED or (c.isalpha() and unicodedata.name(c, "").startswith("LATIN")) for c in name)


def useful_alias(alias: str, name: str) -> bool:
    if alias == name or len(alias) < 3 or len(alias) > 40 or not latin(alias):
        return False
    if alias.isupper() and len(alias) <= 4:  # codes such as airport ids
        return False
    return True


def main(src: str, out: str) -> None:
    rows = []
    with open(src, encoding="utf-8") as f:
        for line in f:
            c = line.rstrip("\n").split("\t")
            fclass, fcode, admin1 = c[6], c[7], c[10]
            if fclass != "P" and (fclass, fcode) not in KEEP:
                continue
            region = REGIONS.get(admin1)
            if region is None:
                continue
            name = c[1].strip()
            aliases = []
            for a in [c[2]] + c[3].split(","):
                a = a.strip()
                if useful_alias(a, name) and a not in aliases:
                    aliases.append(a)
            pop = int(c[14] or 0)
            rows.append((name, region, c[4], c[5], str(pop), "|".join(aliases)))
    rows.sort(key=lambda r: (r[1], r[0], -int(r[4])))
    with open(out, "w", encoding="utf-8") as f:
        for r in rows:
            f.write("\t".join(r) + "\n")
    print(f"{len(rows)} places written to {out}")


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    main(sys.argv[1], sys.argv[2])
