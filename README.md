# MillWatch

Saját, magyar nyelvű Android app a WOWME Prisma okosórához, a gyári VeryFit helyett.

- **Ma:** 24 órás napgyűrű (lépések, alvás, pulzus), mai értékek
- **Egészség:** alvás, pulzus, lépések, stressz, véroxigén, edzések
- **Értesítések:** appok szerint kapcsolható, próbaértesítéssel
- **Óra:** ébresztők, fényerő, számlap, nyelv, időjárás, emlékeztetők, telefonkereső, zenevezérlés

A mérések a telefonon maradnak, nincs fiók. Internetet csak az időjáráshoz használ (Open-Meteo).

## Letöltés

A legfrissebb APK a [Releases](../../releases/tag/teszt) oldalon van, minden feltöltés után a GitHub fordítja le.
Az `app/teszt.keystore` nyilvános tesztkulcs, végleges kiadáshoz nem szabad használni.

## Felépítés

- `app.html`: a teljes felület, böngészőben mintaadatokkal is megnyitható
- `Proto.java`: az óra protokollja, Android nélkül is tesztelhető
- `WatchService.java`: háttérkapcsolat, szinkron, beállítások
- `NotifyService.java`, `Phone.java`: értesítések, csörgés, zene
- `Store.java`: adatbázis
- `index.html`: a korábbi óratesztelő weboldal

## Források és licenc

A VeryFit (IDO) protokoll kezelése a [Gadgetbridge](https://codeberg.org/Freeyourgadget/Gadgetbridge) VeryFit-támogatásán alapul,
a kutatásban segített a [toobur-veryfit-research](https://github.com/d3nd3/toobur-veryfit-research).
Emiatt a MillWatch licence AGPL-3.0, lásd: [LICENSE](LICENSE). Betűtípus: Bricolage Grotesque (OFL, `fonts/OFL.txt`).
