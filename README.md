# MillWatch

Saját, magyar nyelvű társalkalmazás a WOWME Prisma okosórához.

## Jelenlegi állapot

`index.html`: óratesztelő. Androidos Chrome-ban, Bluetoothon csatlakozik az órához, és megmutatja:

- van-e magyar nyelv az óramenüben, és jelzi-e az óra a nyelvletöltést
- a töltöttséget, a rendszerverziót és a támogatott funkciókat

Egy gombbal kipróbálja a magyar menüt, és vissza is állítja a nyelvet. Firmware-hez nem nyúl.
Az adatok a telefonon maradnak, az oldal nem küld semmit sehová.

## Android app

Ugyanez a felület appként is fut: beolvassa az órán lévő QR-kódot, és Bluetoothon csatlakozik.
Minden feltöltés után a GitHub lefordítja, a letölthető fájl a [Releases](../../releases/tag/teszt) oldalon van.
Az `app/teszt.keystore` nyilvános tesztkulcs, végleges kiadáshoz nem szabad használni.

## Protokoll

Az óra a VeryFit (IDO) protokollt használja, Bluetooth-szolgáltatás: `0x0AF0`.
A parancsok leírásának forrása:

- [Gadgetbridge](https://codeberg.org/Freeyourgadget/Gadgetbridge), VeryFit-támogatás
- [toobur-veryfit-research](https://github.com/d3nd3/toobur-veryfit-research)
