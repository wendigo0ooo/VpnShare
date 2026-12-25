# VpnShare (VPN/ağ paylaşımı — yerel proxy)
Cihazın ağını (Wi-Fi Direct hotspot, yerel hotspot veya mevcut LAN; aktif VPN dahil)
diğer cihazlara paylaşan Android uygulaması; cihazda yerel HTTP/SOCKS5 proxy + QR ile bağlantı.

- Kod: `~/VpnShare` (git repo, son commit `4fb7772` v2.9, 2026-10-16) · APK arşivi `~/VpnShareAPK`
- Paket `com.wendigo0ooo.vpnshare` · sürüm **2.9** (code 11) · minSdk 26, target 35
- CI `.github/workflows` yalnız **debug** APK üretir (artifact `apk`); release imzası yok.
- Yüklü APK cihazdan çekildi (2026-12-03, `pm path` → base.apk): **debug imzalı**
  (CN=Android Debug, SHA-256 `69baf4a0…`), 5.929.599 B, sha256 `5e4fe8e5…`.
  Kopyalar: `Download/VpnShare-2.9.apk` + `~/VpnShareAPK/VpnShare-2.9-yuklu.apk`.
- Not: CI debug keystore'u cihazdakinden farklı olduğu için yeniden build edilen APK
  yüklü sürümün üstüne kurulmaz (kaldır-kur gerekir); bu yüzden cihazdan çekilen APK yedek.
- **Teşhis (2026-12-03):** "bağlanan cihazda bazı uygulamalar internet görmüyor"
  araştırması (kod tamamı okundu + birincil kaynaklar). Kök nedenler:
  (1) Wi-Fi Direct/LocalOnlyHotspot ağında `NET_CAPABILITY_INTERNET`/`VALIDATED`
  yok; proxy bunu eklemez → ConnectivityManager'a bakan uygulamalar çevrimdışı;
  (2) Android sistem proxy'si HTTP-only + advisory; Flutter/Unity/Telegram/
  WhatsApp/oyunlar/raw soket yok sayar; SOCKS5 sistem proxy alanına girilemez;
  (3) proxy yalnız TCP (UDP/QUIC/WebRTC yok; SOCKS5 UDP ASSOCIATE reddediliyor);
  (4) QR yalnız Wi-Fi, proxy elle; (5) VPN LAN izni/kill switch/split tunneling.
  **Kullanıcı doğrulaması:** Telefonda VPN uygulaması (TUN) açıkken WhatsApp/Meet
  dahil her şey sorunsuz; aynı VPN telefonda açıkken VpnShare ile paylaşılıp
  tablette kullanılınca YouTube/çoğu uygulama çalışıyor, WhatsApp + Google Meet
  çalışmıyor → fark TUN (TCP+UDP) vs HTTP proxy (yalnız TCP). WhatsApp HTTP proxy
  kabul etmez (kendi proxy alanı yalnız saf TCP relay; aramalar kapalı); Meet
  WebRTC/UDP ve Android WebRTC proxy kullanmaz. Çözüm: istemci VpnService TUN +
  sunucu UDP relay (veya tablette doğrudan VPN uygulaması).
  Rapor: `VpnShare/docs/teshis-raporu-2026-12-03.md`.
- **Geliştirme planı (2026-12-03):** `VpnShare/docs/gelistirme-plani-2026-12-03.md`.
  Faz 1: SOCKS5 UDP ASSOCIATE + relay (sunucu; mevcut HTTP proxy korunur).
  Faz 2A: tablette NekoBox TUN (hızlı test). Faz 2B: VpnShare'e VpnService +
  hev-socks5-tunnel AAR (MIT) istemci modu. Hedef: WhatsApp mesaj/arama + Meet.
- **3.0 geliştirme başladı (2026-12-03):** kullanıcı kararı "aynı uygulama kalsın"
  → tek APK hem sunucu hem istemci. AAR `app/libs/hev-socks5-tunnel.aar` (v2.20.0,
  MIT, 4 ABI, `hev.htproxy.TProxyService`, AAR minSdk 29 → app minSdk 29).
  Lane A: `Socks5Server` UDP ASSOCIATE + yeni `Socks5UdpRelay.kt`; Lane B:
  `VpnClientService` (VpnService/TUN + config YAML) + MainActivity "Paylaş/Bağlan"
  rol UI + manifest/build. Test: `tools/test-socks5-udp.py`. Sürüm 3.0 (code 12).
  **3.0 TAMAM (2026-12-03):** CI run `47104770422` **yeşil** (2m20s, APK +
  `apk-latest` release). APK `Download/vpnshare/VpnShare-3.0-debug.apk`
  (13,6 MB, sha256 `4ce7afd3…`, debug imzası `c8f091be…`, minSdk 29, 4 ABI).
  UDP relay bağımsız JVM testi **PASS** (SOCKS5 UDP ASSOCIATE + DNS 1.1.1.1
  → 2 cevap). **Eski yüklü 2.9 imzası `69baf4a0…` farklı → önce eski VpnShare
  kaldırılmalı, sonra 3.0 kurulmalı.**
  **Cihaz testi BAŞARILI (2026-12-03):** telefon **VpnShare Hotspot** + tablet
  **3.0 Bağlan** ile bağlantı çalışıyor; kullanıcı "sorun yok, çalışıyor" dedi
  (public IP sızıntısı testi dahil). WhatsApp mesaj/arama ve Meet detayları
  kullanıcıyla konuşulacak. **Ders:** Android'in sistem hotspot'u VPN'i paylaşmaz
  (tethered trafik VPN'i bypass eder); VPN'li paylaşım için VpnShare Hotspot +
  tablet TUN istemci şart. minSdk 29 (Android 10+).
- **Lane A TAMAM (2026-12-03):** `Socks5Server.kt` method negotiation (auth açıksa
  RFC1929 0x02, kapalıysa 0x00) + cmd=3 UDP ASSOCIATE + `Socks5UdpRelay.kt` (RFC1928
  zarf çöz/üret, ATYP 1/3/4, FRAG!=0 düşür, 60 sn idle, TCP kontrol EOF→kapanış,
  `ClientStats` up/down). IPv6 için ikinci DatagramSocket (ortam yoksa sessizce kapalı).
  Doğrulama: `kotlinc -language-version 2.0 -api-version 2.0` Android'siz derleme
  temiz; Python e2e **10 PASS** (IPv4/domain zarf, FRAG, port 0, CONNECT regresyon,
  TCP kapanışı, auth 0xFF/1,1/doğru auth UDP+CONNECT) + **idle 60 sn PASS**;
  IPv6 uçtan uca SKIP (Termux JVM'de `IPv6 not available`). Değişen dosya yalnız
  `Socks5Server.kt` + yeni `Socks5UdpRelay.kt`; ProxyEngine/ProxyAuth/ShareState
  gerekmedi. Test betiği: `$PREFIX/tmp/opencode/socks-build/e2e.py`.
- **Misafir/eş-dost paylaşımı (2026-12-03 konuşması):** kullanıcı uygulamayı her
  cihaza kurmak istemiyor; eş/dost için WhatsApp/Meet/UDP şart değil, tarayıcı
  yeterli. Araştırma: stok Android 14–16 tethering trafiği VpnService'i bypass eder
  (Google issue #472139317, Oca 2026 "infeasible"); root'suz ÇÖZÜM = Shizuku
  "test network" (test TUN + `TetheringManager.setPreferTestNetworks`) → hotspot
  istemcileri VPN'den çıkar, misafirde sıfır kurulum. Hazır araçlar: **Shizzi**
  v0.6.0 (MIT, Android 11+/13+, Shizuku 13.6+; VPN tam tünel şart, split tunneling
  kapalı, Always-on VPN sorunlu), VPNHotspot canary (Shizuku modu), v2rayNG PR
  #5903 (merge değil). APK'lar indirildi: `Download/shizzi-test/`
  (`shizzi-v0.6.0-release.apk` SHA256 `66248c03…` doğrulandı +
  `shizuku-v13.6.0.apk`); kullanıcı testi bekliyor (ADB bağlı değil, elle kurulum).
  **Kullanıcı kararı:** kendi tabletinde 3.0 tam tünel yeterli; eş/dost için
  uygulamasız HTTP proxy (Wi-Fi proxy ayarı) yeterli, Shizzi/QR zorunlu değil.
  Önerilen küçük UX (yapılmadı): Paylaş ekranında "Misafir proxy IP:port
  [Kopyala]" + Android/iPhone ayar talimatı.
- **Kapsamlı bug/risk taraması + düzeltmeler (2026-12-19, v3.0.1 / code 13):**
  - `Relay.pipe` half-close: bir yön EOF olunca diğer yön de kapatılıyordu → yön başına
    `shutdownOutput`, iki yön bitince kapatma; `copyStream` bool döner.
  - `ShareService.fail()`: foreground servis/bildirim ve hotspot/P2P açık kalıyordu →
    `preservedError` ile error onDestroy'a taşınır, motor+hotspot kapatılır, `stopSelf`.
    `onNetworkLost` aynı `preservedError` akışına bağlandı.
  - `VpnClientService` IPv6 leak: TUN yalnız IPv4'tü → `fc00::2/126` + `addRoute("::",0)`
    + config `tunnel.ipv6: 'fc00::2'` (hev README + v2rayNG CoreVpnService deseni).
  - `Socks5Server`/`HttpProxyServer`: accept hata döngüsünde 100 ms uyku (CPU spin),
    30 sn el sıkışma/başlık SO_TIMEOUT'u (aktarımda 0), connect hata → remote close,
    HTTP origin-form'da Host:port kullanımı + `URI` parse hatası 400 + satır/başlık sınırı.
  - `Socks5UdpRelay`: ATYP 3 domain için 60 sn TTL'li çözümleme önbelleği (her pakette
    bloklayan DNS yok).
  - `MainActivity`: target 35 edge-to-edge inset padding (`rootScroll`), `renderDevices`
    yapısal imza + `updateDeviceTraffic` (trafikte her saniye rebuild yok), pause→resume
    hız drift sıfırı, onDestroy handler temizliği, IPv4 doğrulama (leading-zero/0.x/255.x).
  - `ClientStats`: atomik `infoFor` (yarışta çift ters DNS yok).
  - Doğrulama: Android'siz `kotlinc` derleme temiz; JVM harness + Python e2e **14/14 PASS**
    (`$PREFIX/tmp/opencode/vpnshare-verify/{classes.jar,harness.jar,e2e.py}`; half-close,
    HTTP origin-form, UDP FRAG/kontrol EOF dahil).
  - **3.0.1 CI yeşil (2026-12-19):** run `50401753371` (1m51s). APK
    `~/Download/vpnshare/VpnShare-3.0.1-debug.apk` (13.643.344 B, sha256 `4754a10f…`);
    kopyalar: Android `Download/vpnshare/VpnShare-3.0.1-debug.apk` +
    `~/VpnShareAPK/VpnShare-3.0.1-debug.apk` arşivi (2026-12-19).
    `apk-latest` release güncel. Cihaz testi bekliyor (3.0 üstüne güncelleme; aynı CI
    debug imzası, versionCode 13 > 12).
  - Bilinçli/kalan: auth kapalı (LAN'a açık proxy; `ProxyAuth` ölü), `BlockList.reset`
    her başlatmada, P2P `createGroup` BUSY yarışı, rotate'te Wi-Fi pending kaybı,
    `TUN_DNS=1.1.1.1`, adaptive ikon yok. Misafir proxy UX hâlâ yapılmadı.
- **3.0.2 (2026-12-25): IPv6 TUN regresyonu geri alındı — IPv4-only istemci.**
  Kök neden: 3.0.1'de eklenen `addRoute("::",0)` + `tunnel.ipv6: fc00::2`, IPv6 çıkışı
  olmayan paylaşım ağında IPv6 tercih eden uygulamaların bağlantılarını askıda bırakıp
  SOCKS5 reddine düşürüyordu (tablet testi: opencode "Cannot connect to API: The socket
  connection was closed unexpectedly"; `curl -6` timeout, `curl -4` OK; HTTP 80 OK).
  Düzeltme: `VpnClientService`'ten IPv6 adres/route/config satırı kaldırıldı (3.0 davranışı).
  CI run `51790193263` **yeşil**; APK `~/Download/vpnshare/VpnShare-3.0.2-debug.apk`
  (13.643.344 B, sha256 `0615cc47…`, versionCode 14); arşiv `~/VpnShareAPK/`;
  `apk-latest` release güncel. Workflow APK adı da 3.0.2 yapıldı (commit `fafce35`).
  **Tablet testi bekliyor** (ADB ağı kapandı; kullanıcı paylaşımı açınca kurulup test edilecek).
