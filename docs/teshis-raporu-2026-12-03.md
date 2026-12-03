# VpnShare 2.9 — “Bazı uygulamalar internet bağlantısını görmüyor” teşhis raporu

- Tarih: 2026-12-03
- İncelenen sürüm: `com.wendigo0ooo.vpnshare` 2.9 (versionCode 11), commit `4fb7772`
- Yöntem: kaynak kodun tamamının okunması (1.699 satır Kotlin) + Android platform davranışının birincil kaynaklarla doğrulanması
- Kapsam: yalnız teşhis/araştırma; kod değişikliği yapılmadı

---

## 0. Yönetici özeti

Şikâyetin (“bağlanan cihazda bazı uygulamalar internet bağlantısını görmüyor”) en olası üç kök nedeni:

1. **İstemci cihazın bağlı olduğu ağ, Android’de “internetli ağ” olarak işaretlenmiyor.**
   Wi-Fi Direct (P2P) ve `LocalOnlyHotspot` ağları tipik olarak `NET_CAPABILITY_INTERNET` taşımaz; `NET_CAPABILITY_VALIDATED` de oluşmaz. Sistem proxy ayarı bu yetenekleri **eklemez**. `ConnectivityManager`/`NetworkCapabilities` üzerinden “internet var mı?” diye bakan uygulamalar, proxy çalışıyor olsa bile istek atmadan “bağlantı yok” moduna geçer.

2. **Android’in Wi-Fi proxy ayarı yalnız HTTP/HTTPS içindir, zorunlu değildir ve uygulama bazında yok sayılabilir.**
   Android’in kendi ayar ekranı bile “HTTP proxy tarayıcı tarafından kullanılır, diğer uygulamalar tarafından kullanılmayabilir” uyarısını gösterir. Flutter/Dart, Unity, Xamarin, ham soket kullanan uygulamalar, Telegram/WhatsApp gibi kendi protokolünü kullananlar ve oyunlar sistem proxy’sini hiç kullanmaz. SOCKS5, Android’in sistem proxy alanında **seçilemez** (yalnız HTTP proxy alanı vardır).

3. **VpnShare yalnız TCP taşır; UDP/QUIC ve UDP üzerinden DNS yoktur.**
   HTTP proxy yalnız TCP’dir; SOCKS5 sunucusu da yalnız `CONNECT` (TCP) komutunu kabul eder, `UDP ASSOCIATE` reddedilir. QUIC/HTTP3, sesli-görüntülü arama, oyun trafiği, WebRTC ve UDP DNS bu yoldan geçemez.

Bunların yanında daha küçük ama gerçek etkileri olan nedenler: QR kodun yalnız Wi-Fi bilgisi içermesi (proxy’nin elle girilmesi), proxy ayarının ağ başına olması, VPN uygulamasının “LAN izni”/kill switch davranışı ve HTTP proxy’de WebSocket `ws://` / IPv6 / Host-port kenar durumları.

**Kısa hüküm:** VpnShare’in proxy’si “proxy kullanmayı bilen” uygulamalar için çalışıyor; Android’in ağ durumu API’sine bakan veya kendi TCP/UDP yığınını kullanan uygulamalar için tek başına yeterli değil. Kök neden büyük ölçüde uygulama kodu değil, **Android’in proxy ve ağ doğrulama modeli**dir.

---

## 1. Uygulamanın gerçek mimarisi (koddan)

### 1.1 Üç paylaşım modu

| Mod | Ne yapar | Arayüz |
|---|---|---|
| Wi-Fi Direct (P2P) | `WifiP2pManager.createGroup()` ile grup sahibi olur; SSID/şifre üretir | `p2p*` arayüzü |
| Hotspot | `WifiManager.startLocalOnlyHotspot()` ile yerel hotspot açar | `ap*` / `swlan*` / `softap*` |
| Aynı Ağ (LAN) | Cihazın mevcut Wi-Fi IP’sini kullanır | `wlan*` |

- `ShareService.kt:84-101` mod seçimi; `:134-187` hotspot; `:189-225` P2P; `:91-94` LAN.
- `Net.kt:10-15` arayüz önceliği ve `tun/rmnet/ccmni` dışlama.

### 1.2 Proxy çekirdeği

- `ProxyEngine.kt:20-26`: **HTTP proxy** (varsayılan 8282) + **SOCKS5** (varsayılan 1080) birlikte başlar.
- `HttpProxyServer.kt:25`: `0.0.0.0` üzerinde dinler (LAN’dan erişilebilir).
  - `CONNECT` (HTTPS) tüneli: `:91-106`.
  - Düz HTTP forward: `:109-149`.
  - `Connection: close` ve hop-by-hop başlık silme: `:139-142`.
- `Socks5Server.kt:70-142`: yalnız `cmd == 1` (TCP CONNECT). `cmd != 1` → `5,7` (command not supported), yani **UDP ASSOCIATE yok**: `:117-121`.
- `Relay.kt:11-43`: iki yönlü byte kopyalama; TCP dışında bir şey taşımaz.
- `ProxyAuth.kt`: tanımlı ama **hiçbir yerde çağrılmıyor** (ölü kod); proxy’de kimlik doğrulama yok.

### 1.3 İstemci tarafı deneyim

- QR kod **yalnızca** `WIFI:T:WPA;S:<ssid>;P:<şifre>;;` içeriyor: `MainActivity.kt:285-290`.
- Proxy bilgisi QR’da yok; kullanıcı elle giriyor: `strings.xml:22` (“proxy’yi ayrıca elle gir”), `:34` (nasıl bağlanılır).
- HTTP ve SOCKS5 adresleri ekranda gösteriliyor: `MainActivity.kt:272-280`.
- Android’in Wi-Fi proxy ayarı **ağ başına**dır; P2P SSID’si her oturumda değişebilir → ayar kaybolur/eskir.

### 1.4 VPN ile ilişki

- Uygulama VPN’i “algılamıyor”; proxy soketleri cihazın kendi route tablosundan çıkar. Cihazda VPN varsa proxy trafiği VPN tünelinden gider (istenen davranış).
- Android’in kendi tethering/hotspot trafiği VPN’den geçmez; bu yüzden proxy yaklaşımı doğru seçimdir (bkz. N5).
- `strings.xml:34`: “VPN uygulamanda ‘LAN/yerel ağ’ erişimini aç” uyarısı var.

---

## 2. Kök neden adayları (öncelik sırası)

### N1 — Ağ doğrulaması: P2P/LocalOnlyHotspot ağında `INTERNET` ve `VALIDATED` yok

**Mekanizma**
- Android’de bir ağın “internetli” sayılması `NetworkCapabilities.NET_CAPABILITY_INTERNET` ve gerçek erişim testi `NET_CAPABILITY_VALIDATED` ile olur.
- Android geliştirici belgesi açıkça söylüyor: “A carrier’s mobile network typically has the INTERNET capability, while **a local P2P Wi-Fi network typically doesn’t**.”
- `LocalOnlyHotspot` da adı üzerine “local only”dir; internet capability’si yoktur.
- Sistem, captive portal/validation için `http://connectivitycheck.gstatic.com/generate_204` gibi probe’lar kullanır; bu probe’lar ağ `INTERNET` capability’si taşımıyorsa hiç çalışmaz. Proxy ayarı bu capability’yi **eklemez**.
- AOSP `NetworkMonitor`, proxy varsa probe’u proxy üzerinden deneyebilir; ancak bu yalnız `INTERNET` capability’si olan ağlarda anlamlıdır. P2P/LOSH ağında validation zaten devre dışı kalır.

**Etki**
- `ConnectivityManager.registerNetworkCallback(... NET_CAPABILITY_INTERNET ...)`, `getActiveNetwork()`, `NetworkCapabilities.hasCapability(INTERNET)` kullanan uygulamalar ağı “internetsiz” görür.
- Bazı uygulamalar “çevrimdışı” moda geçer, istek atmaz, “İnternet bağlantınızı kontrol edin” gösterir.
- Chrome gibi proxy’ye doğrudan bağlanan uygulamalar çalışmaya devam eder; bu yüzden tablo “bazı uygulamalar çalışıyor, bazıları çalışmıyor” görünür.

**Kanıt**
- Android Developers — *Read network state*: “A carrier’s mobile network typically has the INTERNET capability, while a local P2P Wi-Fi network typically doesn’t.”
- Android Developers — *NetworkCapabilities*: `NET_CAPABILITY_VALIDATED` “actual connectivity” içindir; captive portal/DNS olmayan ağda oluşmaz.
- Android Developers — *Captive portal API support*: probe’lar HTTP/HTTPS iledir; Android 5+ captive portal algılama.
- AOSP `NetworkMonitor.java` (LineageOS/Git): proxyInfo varsa DNS/HTTP probe’ları proxy üzerinden denenir; ancak P2P ağında `INTERNET` capability’si olmadığı için bu yol tek başına “internet var” sonucu üretmez.

**İstemcide doğrulama**
- Wi-Fi simgesinde “internet yok” ünlem işareti var mı?
- `adb shell dumpsys connectivity` → ilgili ağın `NetworkCapabilities` çıktısında `INTERNET`/`VALIDATED` var mı?
- Aynı uygulama “Aynı Ağ” modunda (istemci zaten internete sahipken) çalışıyor mu? Çalışıyorsa fark ağ doğrulamasıdır.

---

### N2 — Proxy’yi kullanmayan / kullanamayan uygulamalar

**Mekanizma**
- Android’in Wi-Fi proxy ayarı bir **“advisory” (öneri)** ayardır; uygulama kendi HTTP istemcisini kurarken `Proxy.NO_PROXY` seçebilir veya hiç `ProxySelector` kullanmayabilir.
- Android’in kendi ayar ekranındaki uyarı: *“The HTTP proxy is used by the browser but may not be used by other apps.”*
- Proxy’yi kullanan tipik katmanlar: OkHttp, `HttpURLConnection`, Android WebView (sistem proxy’sini kullanır), Chrome.
- Proxy’yi **kullanmayan** tipik gruplar:
  - **Flutter/Dart** (`HttpClient` sistem proxy’sini okumaz; Flutter issue #26359 hâlâ açık).
  - **Unity / Xamarin** (kendi yığınları; çoğunlukla proxy-unaware).
  - **Telegram** (MTProto; kendi proxy ayarı gerekir), **WhatsApp** (kendi soketleri; sistem proxy desteği yok).
  - **Oyunlar** (ham soket/UDP), **WebRTC**, **MQTT/XMPP**, **gRPC özel kanal**.
  - Bazı güvenlik/banka SDK’ları `Proxy.NO_PROXY` kullanır.
- Proxy’yi kullanan uygulamalarda bile bağlantı havuzu (HTTP/2 keep-alive) proxy ayarı değişmeden önce açılmışsa eski bağlantı devam eder; ayar sonrası force-stop gerekebilir (NVISO proxy checklist).

**Etki**
- VpnShare’in “Bağlı cihazlar” panelinde bu uygulamaların host istekleri **hiç görünmez**; proxy’ye hiç uğramazlar.
- Çalışan uygulamalar proxy’ye uğradığı için panelde host/UA görünür.

**Kanıt**
- Android’in kendi proxy uyarısı (AOSP/Android settings).
- NVISO “Proxying Android app traffic — Common issues / checklist”: Flutter, Xamarin, Unity, raw sockets, QUIC.
- Flutter issue #26359: “App ignores proxy settings”.
- OkHttp dokümanı: `proxy(Proxy.NO_PROXY)` ile sistem proxy’si devre dışı bırakılabilir.

**İstemcide doğrulama**
- Çalışmayan uygulamayı açıp VpnShare panelinde o uygulamaya ait host isteği görünüyor mu?
  - Görünmüyorsa: uygulama proxy’yi kullanmıyor (N2) veya ağ yok sayıyor (N1).
  - Görünüyorsa: istek proxy’ye geliyor; sorun hedef bağlantı/TLS/UDP aşamasında (N3/N6).

---

### N3 — UDP / QUIC / DNS: proxy yalnız TCP

**Mekanizma**
- HTTP proxy yalnız TCP taşır; `CONNECT` tüneli de TCP’dir.
- SOCKS5 tanımında UDP ASSOCIATE vardır; VpnShare bunu **desteklemiyor**: `Socks5Server.kt:117-121` yalnız `cmd == 1` kabul ediyor.
- Android’in sistem proxy ayarı zaten UDP’yi kapsamaz.
- QUIC/HTTP3 UDP 443 kullanır. Chrome, proxy ayarı varken genellikle QUIC’i kapatır; ancak bazı uygulamalar kapatmaz ve doğrudan UDP denemeye devam eder.
- Sesli/görüntülü arama, oyunlar, WebRTC, bazı canlı yayınlar UDP ister.
- DNS: HTTP `CONNECT` hedefi host adı olarak proxy’ye gelir ve **proxy cihazında** çözülür; istemci DNS’i gerekmez. Ancak proxy’yi kullanmayan uygulamalar DNS’i istemci cihazda çözmeye çalışır; P2P/LOSH ağında DNS sunucusu yoktur → başarısız. Private DNS (DoT) ve uygulama içi DoH da proxy’yi atlar.

**Etki**
- “İnternet var ama sesli arama/oyun/QUIC çalışmıyor” tipi şikâyetler.
- Bazı uygulamalar ilk TCP denemesinden sonra UDP’ye düşer ve takılır.

**Kanıt**
- ProxyScout/GeekProxy/Proxynesia: Android Wi-Fi proxy “HTTP/HTTPS only, no UDP, no SOCKS5”.
- VpnShare kodu: `Socks5Server.kt:117-121`; `HttpProxyServer.kt:91-106`.
- Android Developers: `INTERNET`/`VALIDATED` açıklamaları.

---

### N4 — Proxy ayarı ve QR: elle giriş, ağ başına, port karışıklığı

**Mekanizma**
- QR yalnız Wi-Fi bilgisi veriyor; proxy’yi kullanıcı elle giriyor (`MainActivity.kt:285-290`, `strings.xml:22`).
- Android’in Wi-Fi proxy ayarı **yalnızca o Wi-Fi ağına** bağlıdır; ağ değişince (P2P SSID’si her oturumda değişebilir) ayar kaybolur/yanlış ağa bağlı kalır.
- Android’in Wi-Fi proxy alanı **yalnız HTTP proxy** kabul eder. VpnShare hem HTTP (8282) hem SOCKS5 (1080) gösteriyor; kullanıcı 1080’i sistem proxy alanına girerse hiçbir uygulama çalışmaz.
- Mobil veriye geçildiğinde sistem proxy ayarı yoktur (Android’de kullanıcıya açık mobil proxy alanı yoktur).
- P2P SSID’si `DIRECT-...` biçimindedir; bazı istemciler bu SSID’ye normal Wi-Fi istemcisi olarak bağlanmakta zorlanır (N7).

**Etki**
- “Bazı uygulamalar” değil, bazen “hiçbiri” çalışmaz; ya da ağ değişince çalışanlar da durur.
- Kullanıcı SOCKS5 portunu girerse sistem proxy’si HTTP olarak yorumlar → bağlantı hatası.

**Kanıt**
- Android proxy ayarı: HTTP only, per-network, no SOCKS5 (ProxyScout, GeekProxy, Proxynesia).
- VpnShare `ShareState.kt:8-9` portlar; `MainActivity.kt:272-280` iki protokolü de gösteriyor.

---

### N5 — VPN etkileşimi

**Mekanizma**
- Android’de VPN aktifken **hotspot/tethering istemcilerinin trafiği VPN’den geçmez**; bu Android’in bilinçli tasarımıdır (AOSP issue 472139317 “Infeasible”; Proton VPN; Tailscale #2259).
- VpnShare’in proxy yaklaşımı bu sınırı aşmanın doğru yoludur: proxy soketleri **cihazın kendi uygulama trafiği**dir ve VPN tünelinden çıkar.
- Ancak:
  - VPN uygulamasında “LAN/yerel ağ erişimine izin ver” kapalıysa istemci cihaz proxy’ye (LAN IP’sine) erişemeyebilir (Proton VPN “Allow LAN connections”).
  - Kill switch / “VPN olmadan bağlantı kurma” açıksa VPN bağlı değilken proxy çalışmaz.
  - Split tunneling, VpnShare’in trafiğini VPN dışına çıkarabilir → paylaşılan trafik VPN’siz olur (kullanıcı VPN paylaştığını sanır).
  - VPN sağlayıcısı sözleşmesi tethering/paylaşımı yasaklayabilir.
  - VPN’in kendi DNS’i proxy cihazında kullanılır (hedef host çözümü proxy’de) — bu genelde iyidir.

**Etki**
- VPN kapalıyken çalışan bazı uygulamalar VPN açıkken çalışmayabilir (LAN izni/kill switch).
- “VPN paylaşıyorum” sanılır ama istemci trafiği VPN dışına çıkar (split tunneling).

**Kanıt**
- AOSP issue 472139317; Proton VPN “Share VPN connection via Android hotspot” (root olmadan mümkün değil); Tailscale #2259; ics-openvpn FAQ.
- `strings.xml:34` LAN izni uyarısı.

---

### N6 — Kod kaynaklı kenar durumlar (daha küçük etki)

| Bulgu | Yer | Etki |
|---|---|---|
| Düz HTTP’de `Connection: close` + hop-by-hop başlık silme | `HttpProxyServer.kt:139-142` | `ws://` WebSocket upgrade çalışmaz; HTTP/1.1 keep-alive yok (performans) |
| `Host` başlığı `substringBefore(':')` | `HttpProxyServer.kt:110-112` | Host’ta port varsa port kaybolur; IPv6 Host (`[::1]:80`) bozulur (düz HTTP’de nadir) |
| SOCKS5 UDP yok | `Socks5Server.kt:117-121` | UDP/QUIC/oyun/DNS-over-UDP çalışmaz |
| Proxy auth tanımlı ama çağrılmıyor | `ProxyAuth.kt` | Güvenlik değil; işlevi etkilemez |
| QR’da proxy yok | `MainActivity.kt:285-290` | Elle giriş hatası riski |
| `0.0.0.0` dinleme + auth yok | `HttpProxyServer.kt:25` | Aynı ağdaki herkes açık proxy’yi kullanabilir (güvenlik notu) |
| IPv4-only dinleme | `HttpProxyServer.kt:25` | İstemci IPv6 proxy adresi kullanamaz; hedef IPv6 kenar durumları |
| Ters DNS (`canonicalHostName`) | `ClientStats.kt:92-100` | Panelde gecikme; işlevi etkilemez |

Not: `HttpProxyServer` HTTPS için `CONNECT` tüneli açtığından **TLS pinning** sorun değildir; proxy TLS’i sonlandırmıyor, uçtan uca TLS korunur. (Banka uygulamaları yine de proxy/VPN algılayıp reddedebilir.)

---

### N7 — Wi-Fi Direct (P2P) ile normal istemci uyumluluğu

- Wi-Fi Direct grubu, grup sahibi cihazı “AP gibi” davranır ve normal Wi-Fi istemcileri bazen bağlanabilir; ancak bu **P2P istemcisi** için tasarlanmış bir gruptur. Bazı istemciler `DIRECT-...` SSID’sine bağlanır ama DHCP/DNS/route beklentileri farklıdır.
- `LocalOnlyHotspot` normal Wi-Fi istemcileri için daha uyumludur (gerçek AP gibi).
- İstemci cihazın “internet yok” algısı her iki modda da N1’den dolayı vardır; ancak P2P’de bağlantı kararlılığı ve IP dağıtımı daha değişken olabilir.

**Test:** Aynı senaryoyu “Hotspot” modunda tekrarla. Hotspot’ta çalışıp P2P’de çalışmayan uygulamalar varsa N7; ikisinde de aynıysa N1/N2/N3.

---

## 3. Uygulama matrisi (beklenen davranış)

| Uygulama / katman | Sistem proxy’sini kullanır? | VpnShare proxy ile beklenen | Not |
|---|---|---|---|
| Chrome | Evet | Çalışır (HTTP/HTTPS) | Proxy varsa QUIC’i genelde kapatır |
| Android WebView | Evet | Çalışır | `ProxyController` ile override edilmediyse sistem proxy’si |
| OkHttp / HttpURLConnection | Evet (ProxySelector) | Çalışır | `Proxy.NO_PROXY` kullanan SDK’lar hariç |
| Instagram / X / Reddit / Spotify (OkHttp tabanlı) | Genelde evet | Genelde çalışır | Uygulama sürümüne göre değişir |
| YouTube | Cronet/OkHttp karışık | Genelde çalışır | QUIC/UDP etkisi olabilir |
| Telegram | Hayır (MTProto) | **Çalışmaz** | Telegram’ın kendi proxy ayarı gerekir |
| WhatsApp | Hayır (kendi soketleri) | **Çalışmaz** | Sistem proxy desteği yok |
| Flutter uygulamaları | Hayır (Dart HttpClient) | **Çalışmaz** | Flutter issue #26359 |
| Unity / Xamarin oyunları | Çoğunlukla hayır | **Çalışmaz** | Ham soket/UDP |
| WebRTC / sesli-görüntülü arama | Hayır (UDP) | **Çalışmaz** | UDP |
| Oyunlar (online) | Hayır (UDP) | **Çalışmaz** | UDP |
| Banka uygulamaları | Değişken | Çalışabilir/reddedebilir | Proxy/VPN algılama, pinning |
| `ws://` WebSocket kullanan uygulamalar | HTTP proxy | **Çalışmaz** | `Connection: close` upgrade’i bozar; `wss://` CONNECT ile çalışır |

Bu tablo, “bazı uygulamalar çalışıyor, bazıları çalışmıyor” gözleminin neden bu kadar tipik olduğunu açıklar.

---

## 4. Teşhis testleri (istemci cihazda sırayla)

### 4.1 Proxy’nin gerçekten çalıştığını doğrula
```bash
# İstemci cihazda Termux/PC:
curl -v -x http://<SUNUCU_IP>:8282 http://example.com
curl -v -x http://<SUNUCU_IP>:8282 https://example.com
curl -v -x http://<SUNUCU_IP>:8282 http://connectivitycheck.gstatic.com/generate_204
```
- Üçü de başarılıysa HTTP proxy sağlam.
- `generate_204` 204 dönmüyorsa captive portal/validation davranışı bozulur.

### 4.2 SOCKS5 testi
```bash
curl -v -x socks5h://<SUNUCU_IP>:1080 https://example.com
```
- Bu çalışsa bile **Android sistem proxy alanına SOCKS5 girilemez**; yalnız uygulama içi SOCKS5 desteği olan istemciler kullanır.

### 4.3 Hangi uygulamalar proxy’ye geliyor?
- VpnShare ekranındaki “Bağlı cihazlar” listesinde çalışmayan uygulamanın host isteği görünüyor mu?
  - **Görünmüyorsa** → uygulama proxy’yi kullanmıyor (N2) veya ağ yok sayıyor (N1).
  - **Görünüyorsa** → istek proxy’ye geliyor; hedef/TLS/UDP katmanına bak (N3/N6).

### 4.4 Ağ doğrulaması
```bash
adb shell dumpsys connectivity | grep -A 20 "NetworkAgentInfo"
# veya
adb shell cmd connectivity dump
```
- İstemci cihazın bağlı olduğu ağda `INTERNET` ve `VALIDATED` var mı?
- Wi-Fi simgesinde “internet yok” uyarısı var mı?

### 4.5 Mod karşılaştırması
- Aynı uygulamayı sırayla **Wi-Fi Direct → Hotspot → Aynı Ağ** modlarında dene.
- Aynı Ağ’da çalışıp diğerlerinde çalışmıyorsa N1/N7.
- Hiçbirinde çalışmıyorsa N2/N3.

### 4.6 VPN karşılaştırması
- VPN kapalıyken ve açıkken aynı testi yap.
- VPN uygulamasında “LAN/yerel ağ erişimi” açık mı, kill switch kapalı mı?
- Split tunneling’de VpnShare hariç tutulmuş mu?

### 4.7 UDP/QUIC testi
- Proxy üzerinden UDP geçmediğini doğrula (SOCKS5 UDP ASSOCIATE zaten reddediliyor).
- Aynı uygulamanın ayarlarında QUIC/HTTP3 kapatma seçeneği varsa kapatıp tekrar dene.

### 4.8 DNS
- İstemci cihazda `nslookup example.com` (proxy’siz) → P2P/LOSH’ta başarısız olması normaldir.
- Proxy’li `curl https://example.com` çalışıyorsa DNS sorunu yoktur (host proxy’de çözülür).

---

## 5. Kesin teşhis için gereken bilgiler

Aşağıdakiler netleşirse raporu tek sayfaya indirebiliriz:

1. **Çalışmayan uygulamalar** (isim listesi) ve **çalışanlar**.
2. İstemci cihaz: model + Android/iOS sürümü.
3. Bağlantı modu: Wi-Fi Direct / Hotspot / Aynı Ağ.
4. VPN: hangi uygulama; “LAN izni”, kill switch, always-on, split tunneling durumu.
5. Proxy ayarı: HTTP 8282 mi, SOCKS5 1080 mi; IP doğru mu; her bağlantıda elle mi giriliyor.
6. VpnShare “Bağlı cihazlar” panelinde çalışmayan uygulamanın isteği görünüyor mu?
7. İstemci cihazda Wi-Fi simgesinde “internet yok” uyarısı var mı?

---

## 6. Çözüm yönleri (yalnız araştırma özeti; kod değişikliği yapılmadı)

| Yaklaşım | Neyi çözer | Sınırı |
|---|---|---|
| İstemci tarafında **VpnService (TUN) tüneli** | Proxy’yi kullanmayan TCP uygulamaları, `INTERNET`/`VALIDATED` algısı | UDP ayrıca ele alınmalı; tek VPN hakkı; istemci uygulaması gerekir |
| Sunucuda **SOCKS5 UDP ASSOCIATE / UDP relay** | QUIC, DNS, oyun, WebRTC (uygulama SOCKS5 UDP destekliyorsa) | Android sistem proxy’si yine kullanmaz; istemci desteği gerekir |
| **QR/PAC ile proxy otomasyonu** | Elle giriş hataları | Android Wi-Fi QR’ı proxy parametresi taşımaz; ayrı uygulama/derin bağlantı gerekir |
| **Hotspot modunu öne çıkarma** | P2P uyumluluk sorunları | `LocalOnlyHotspot` yine `INTERNET` capability’siz |
| **DNS/Private DNS ayarı** | DNS kaynaklı kopmalar | Proxy’yi kullanmayan uygulamalarda tek başına yetmez |
| HTTP proxy’de **WebSocket/keep-alive/Host-port düzeltmeleri** | `ws://` ve kenar durumlar | UDP/QUIC’i çözmez |

**Not:** Android’de VPN aktifken hotspot istemcilerini VPN’den geçirmek root olmadan mümkün değildir; bu yüzden proxy yaklaşımı doğrudur. Ancak proxy’nin “her uygulamayı” kapsaması Android’in kendi modelinde garanti edilmez.

---

## 7. Kaynaklar

- Android Developers — *Read network state* (P2P Wi-Fi ağında `INTERNET` capability’si tipik olarak yok): https://developer.android.com/develop/connectivity/network-ops/reading-network-state
- Android Developers — *NetworkCapabilities* (`NET_CAPABILITY_VALIDATED`): https://developer.android.com/reference/android/net/NetworkCapabilities
- Android Developers — *Captive portal API support*: https://developer.android.com/about/versions/11/features/captive-portal
- AOSP `NetworkMonitor.java` (captive portal probe’ları ve proxyInfo): https://android.googlesource.com/platform/frameworks/base/+/eeef75b6266dee8127bb0bcd1c241059602ca791/services/core/java/com/android/server/connectivity/NetworkMonitor.java
- ProxyScout — Android Wi-Fi proxy’si HTTP-only, per-network, advisory, SOCKS5 yok: https://proxyscout.net/en/blog/how-to-use-proxies-on-android-and-why-wi-fi-proxy-settings-only-offer-http-not-socks5
- GeekProxy — Android proxy rehberi (HTTP-only, uygulama bazlı fark): https://geekproxy.io/tutorials/android
- Proxynesia — Android proxy yöntemleri karşılaştırması: https://proxynesia.com/guides/proxy-on-android
- NVISO — *Proxying Android app traffic — Common issues/checklist*: https://blog.nviso.eu/2020/11/19/android-proxy-checklist/
- Flutter issue #26359 — Flutter uygulamaları sistem proxy’sini yok sayıyor: https://github.com/flutter/flutter/issues/26359
- AOSP issue 472139317 — VPN aktifken tethering trafiği VPN’den geçmiyor: https://issuetracker.google.com/issues/472139317
- Proton VPN — Android hotspot ile VPN paylaşımı (root olmadan mümkün değil): https://protonvpn.com/support/share-vpn-connection-android-hotspot
- Tailscale issue #2259 — Android hotspot trafiği VPN’i atlar: https://github.com/tailscale/tailscale/issues/2259
- ics-openvpn FAQ — VPN ve tethering: https://ics-openvpn.blinkt.de/FAQ.html

---

## 8. Kod referansları

- `app/src/main/java/com/wendigo0ooo/vpnshare/HttpProxyServer.kt`
  - `:25` `0.0.0.0` dinleme; `:91-106` CONNECT; `:109-149` düz HTTP; `:139-142` hop-by-hop + `Connection: close`.
- `app/src/main/java/com/wendigo0ooo/vpnshare/Socks5Server.kt`
  - `:70-142` SOCKS5 el sıkışma; `:117-121` yalnız TCP CONNECT (UDP yok).
- `app/src/main/java/com/wendigo0ooo/vpnshare/Relay.kt`
  - `:11-43` TCP relay.
- `app/src/main/java/com/wendigo0ooo/vpnshare/ShareService.kt`
  - `:71-101` mod başlatma; `:134-187` hotspot; `:189-225` P2P; `:235-261` ağ izleyici.
- `app/src/main/java/com/wendigo0ooo/vpnshare/MainActivity.kt`
  - `:285-290` QR yalnız Wi-Fi; `:272-280` HTTP/SOCKS5 adresleri.
- `app/src/main/java/com/wendigo0ooo/vpnshare/ShareState.kt`
  - `:8-9` varsayılan portlar (8282/1080).
- `app/src/main/java/com/wendigo0ooo/vpnshare/Net.kt`
  - `:10-15` arayüz önceliği/dışlama.
- `app/src/main/java/com/wendigo0ooo/vpnshare/ProxyAuth.kt`
  - Tanımlı ama kullanılmıyor.
- `app/src/main/res/values/strings.xml`
  - `:22` “proxy’yi ayrıca elle gir”; `:34` nasıl bağlanılır; `:34` VPN LAN izni notu.

---

## 9. Vaka doğrulaması: WhatsApp ve Google Meet (2026-12-03)

Kullanıcı gözlemi: Bağlantı normal kuruluyor; istemci cihazda **YouTube ve çoğu uygulama çalışıyor**, göze çarpan çalışmayanlar **WhatsApp** ve **Google Meet**. Bu gözlem, raporun N2 (proxy’yi kullanmayan uygulamalar) + N3 (UDP/QUIC) maddelerini doğrudan doğrular; N1 (ağ doğrulaması) tek başına sorun olsaydı YouTube/çoğu uygulama da etkilenirdi.

### 9.1 WhatsApp

- WhatsApp, Android’in sistem HTTP proxy’sini **kullanmaz**; kendi TCP/UDP yığınını kullanır.
- WhatsApp’ın kendi “Proxy” ayarı vardır (Ayarlar → Depolama ve veri → Proxy), ancak bu alan **yalnız saf TCP relay** kabul eder. WhatsApp resmî proxy FAQ’si: “WhatsApp currently does NOT support anything besides TCP proxying… we don’t support running through any intermediary that is a HTTP proxy.”
- Yani VpnShare’in HTTP proxy’si (8282) WhatsApp’ın proxy alanına girilemez; girse de WhatsApp HTTP proxy protokolü konuşmadığı için bağlanmaz.
- WhatsApp resmî olarak proxy açıkken **aramaların çalışmadığını** söylüyor; sesli/görüntülü arama UDP tabanlıdır ve proxy yolundan geçmez.
- Sonuç: Mevcut VpnShare mimarisiyle WhatsApp **mesajlaşma** ancak istemci cihazda tüm TCP’yi proxy’ye zorlayan bir **VpnService/TUN tüneli** ile çalıştırılabilir; WhatsApp’ın kendi proxy alanı VpnShare ile kullanılamaz. **Aramalar** yine çalışmaz (UDP).

### 9.2 Google Meet

- Meet medyası WebRTC’dir: UDP 3478 ve 19302–19309; UDP bloke ise TCP 443’e fallback. Google’ın resmî ağ dokümanı proxy kullanılmamasını önerir; proxy zorunluysa Chrome proxy ayarlarının kullanıldığını, **SOCKS5 desteklenmediğini** ve Meet IP/SNI’larının proxy’den muaf tutulması gerektiğini söyler.
- Android’de WebRTC kütüphanesi sistem proxy’sini **kullanmaz**: `ProxySelector` çağrılmaz, bağlantı doğrudan açılır (discuss-webrtc, 2022; Android WebRTC için proxy desteği yok).
- VpnShare yalnız TCP HTTP CONNECT taşır; UDP relay yoktur. Meet’in signaling istekleri proxy’den geçse bile medya (ses/görüntü) geçmez; toplantıya girilse de ses/görüntü gelmez veya hiç bağlanmaz.
- Sonuç: Meet için istemci tarafında **UDP’yi de tünelleyen** bir VpnService ve sunucuda **UDP relay** (veya TURN benzeri) gerekir. Mevcut VpnShare ile Meet çalıştırılamaz.

### 9.3 Bu vaka için önerilen testler

| Test | Beklenen (mevcut mimari) | Yorum |
|---|---|---|
| WhatsApp’ı VpnShare HTTP proxy ile kullanmayı dene | Çalışmaz | WhatsApp HTTP proxy kabul etmez |
| WhatsApp proxy alanına VpnShare IP:8282 gir | Bağlanmaz | Alan saf TCP relay bekler |
| VpnShare panelinde WhatsApp host isteği ara | Görünmez | WhatsApp sistem proxy’sini kullanmaz |
| Meet’e aynı cihazdan katıl | Bağlanmaz / medya yok | WebRTC UDP, proxy’siz doğrudan çıkar |
| Meet’i “Aynı Ağ” modunda dene | Çalışır | İstemci zaten gerçek internete sahip |

### 9.4 Kaynaklar (vaka)

- WhatsApp proxy FAQ: https://github.com/WhatsApp/proxy/blob/main/FAQ.md
- WhatsApp proxy ayarı (yalnız TCP relay, aramalar kapalı): https://proxynet.io/blog/whatsapp-proxy-settings
- Google Meet ağ gereksinimleri (UDP 3478/19302-19309, proxy önerilmez, SOCKS5 yok): https://knowledge.workspace.google.com/admin/meet/prepare-your-network-for-meet-meetings-and-live-streams
- Meet mobil TLS/SRTP ve port 3478: https://workspaceupdates.googleblog.com/2022/04/new-port-for-google-meet-media-tls-support-mobile.html
- Android WebRTC proxy kullanmıyor (discuss-webrtc): https://groups.google.com/g/discuss-webrtc/c/BfpkeFe0Qy4
- Meet WebRTC ICE adayları (UDP/TCP/SSLTCP): http://www.rtcbits.com/2022/06/webrtc-google-meet.html

### 9.5 Kullanıcı senaryosu (kesinleşti, 2026-12-03)

- **Telefon:** VPN uygulaması açık; WhatsApp ve Google Meet dahil her uygulama sorunsuz çalışıyor.
- **Paylaşım:** Aynı VPN bağlantısı, telefon VPN’deyken VpnShare ile paylaşılıyor.
- **Tablet:** VpnShare istemcisi; YouTube ve çoğu uygulama çalışıyor, **WhatsApp ve Google Meet çalışmıyor**.

**Fark:** Telefon “VPN tüneli” (VpnService/TUN) kullanıyor; VPN uygulaması cihazdaki tüm uygulamaların **TCP + UDP** trafiğini tünele sokuyor. Tablet ise “HTTP proxy” kullanıyor; VpnShare yalnız **TCP HTTP/HTTPS** taşıyor. WhatsApp kendi protokolünü (sistem proxy’sini yok sayar), Meet ise WebRTC/UDP kullanıyor; ikisi de proxy yolundan geçmiyor.

**Sonuç:** VpnShare sunucusu doğru çalışıyor (YouTube/çoğu uygulama kanıtı); eksik olan **istemci tarafı tünel**. Tablet için gereken:
1. **VpnService/TUN istemcisi:** tabletin tüm TCP trafiğini telefonun VpnShare sunucusuna tüneller → WhatsApp mesajları çalışır.
2. **Sunucuda UDP relay** (SOCKS5 UDP ASSOCIATE veya benzeri): WhatsApp aramaları ve Google Meet medyası (UDP 3478/19302-19309) için gerekli.
3. Alternatif pratik çözüm: tablette de aynı VPN uygulamasını açmak (VPN hesabı çoklu cihaz destekliyorsa) — VpnShare’e gerek kalmaz.

Mevcut VpnShare 2.9 bu iki uygulamayı proxy ile çalıştıramaz; bu bir yapılandırma hatası değil, **mimari sınır**dır.
