# Ghana places (Phase D, delivery)

- `gh-places.tsv`: towns, districts and a few landmarks with their region, built from the
  [GeoNames](https://www.geonames.org) Ghana dump by `scripts/build-gh-places.py`.
  GeoNames data is licensed under [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/):
  © GeoNames contributors. Regions follow the 16 regions of 2019 (GeoNames admin1 codes).
- `gh-places-extra.tsv`: neighbourhoods and landmarks GeoNames lacks, written by hand for this project.

To refresh `gh-places.tsv`, download `https://download.geonames.org/export/dump/GH.zip`, unzip `GH.txt`
and run `python3 -I scripts/build-gh-places.py GH.txt src/main/resources/geo/gh-places.tsv`.
