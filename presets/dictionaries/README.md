# Ready-made dictionaries

Munia bundles the three JSON files in this folder for offline use on desktop and Android.
A slug is stable across releases. Each app translates the title locally. The order of words
sets their priority when speech hints are limited. All sets start off. A copy belongs to
the user and does not follow catalogue updates. Only the on/off choice syncs for an original.

The v1 schema uses plain word strings, up to 100 per file, and an empty corrections array.
Run `node --test presets/dictionaries/validate.test.cjs` from the repository root after
installing the desktop dependencies. Keep source acknowledgements with bundled copies.

## Sources

Checked on 2026-12-15. [DATA.GOV.HK terms](https://data.gov.hk/en/terms-and-conditions)
apply to the open data. The Government of the Hong Kong SAR and the respective providers
retain their intellectual property rights. No endorsement is implied.

- **hk-places** covers all 18 district names in the Home Affairs Department
  [district boundary file](https://www.had.gov.hk/psi/hong-kong-administrative-boundaries/hksar_18_district_boundary.json)
  (地區), plus a selection of 24 neighbourhood names checked against the station data.
- **hk-mtr** covers 97 distinct non-empty Chinese station names from MTR Corporation Limited’s
  [lines and stations CSV](https://opendata.mtr.com.hk/data/mtr_lines_and_stations.csv)
  via DATA.GOV.HK. Excludes Light Rail. We use 荔景 and 荔枝角 for the CSV’s 茘景 and 茘枝角,
  following the [MTR passenger guide](https://www.mtr.com.hk/alert/AltTrans/leaflet/KWF.pdf).
- **tech-terms** is an original selection of common tools, languages and protocol names.
  References include the [MDN glossary](https://developer.mozilla.org/en-US/docs/Glossary)
  and the projects’ own names. No descriptions, logos or third-party glossary are bundled.
