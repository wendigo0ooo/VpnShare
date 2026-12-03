# VpnShare 3.0 — VPN paylaşımını tüm uygulamalara taşıma planı

- Tarih: 2026-12-03
- Mevcut: VpnShare 2.9 (HTTP 8282 + SOCKS5 1080, yalnız TCP)
- Hedef: Tablet VpnShare’e bağlanınca **WhatsApp mesajları, WhatsApp aramaları, Google Meet, YouTube ve tüm uygulamalar** çalışsın; telefonun VPN’i paylaşılsın.

## 1. Neden mevcut mimari yetmiyor

| Katman | Mevcut 2.9 | Gereken |
|---|---|---|
| Taşıma | HTTP proxy + SOCKS5 (yalnız TCP) | TUN (tüm IP trafiği: TCP + UDP + DNS) |
| İstemci | Tablet Wi-Fi proxy ayarı (elle) | VpnService/TUN istemcisi (şeffaf) |
| UDP | Yok (SOCKS5 UDP ASSOCIATE reddediliyor) | SOCKS5 UDP ASSOCIATE + UDP relay |
| WhatsApp | Sistem proxy’sini kullanmaz | TUN tüm TCP’sini yakalar |
| Meet | WebRTC/UDP | TUN + UDP relay |

Telefonda VPN uygulaması TUN kullandığı için sorun yok; tablet HTTP proxy kullandığı için WhatsApp/Meet dışarıda kalıyor.

## 2. Hedef mimari

```
Tablet uygulamaları
      │  (tüm TCP/UDP/DNS)
      ▼
VpnService TUN (tablet)
      │  hev-socks5-tunnel (tun2socks)
      ▼
SOCKS5 TCP + UDP  ──────►  VpnShare sunucusu (telefon, 1080)
                              │  TCP CONNECT / UDP relay
                              ▼
                        Telefonun VPN’i / interneti
```

- **SOCKS5 TCP:** mevcut `Socks5Server` (CONNECT) korunur.
- **SOCKS5 UDP:** yeni `UDP ASSOCIATE` + relay (RFC 1928). DNS (UDP 53) da bu yoldan gider.
- **HTTP proxy (8282):** geriye uyumlu kalır; eski istemciler bozulmaz.
- **Kimlik doğrulama:** mevcut `ProxyAuth` (şu an ölü kod) SOCKS5’e bağlanır; LAN’a açık relay riski azalır (opsiyonel).

## 3. Faz 1 — Sunucu: SOCKS5 UDP relay (VpnShare 3.0)

### Kod
- `Socks5Server.kt`: `cmd == 3` (UDP ASSOCIATE) desteği.
- Yeni `Socks5UdpRelay.kt`:
  - İstemci TCP kontrol bağlantısı açık kaldıkça UDP oturumu yaşar.
  - UDP soketi bind; istemciye `BND.ADDR/BND.PORT` döner.
  - RFC 1928 datagram zarfı: `RSV(2) FRAG(1) ATYP(1) DST.ADDR DST.PORT DATA`.
  - `FRAG != 0` düşürülür (parçalama yok).
  - ATYP 1/3/4 (IPv4/domain/IPv6) hedef çözümü.
  - Zaman aşımı + soket temizliği; `ClientStats` entegrasyonu.
- `ProxyEngine`: UDP relay portu/yaşam döngüsü.
- `ProxyAuth`: opsiyonel kullanıcı/şifre (SOCKS5 RFC 1929).

### Testler
- Python UDP echo sunucusu ↔ relay.
- DNS: `nslookup`/`dig` (UDP 53) relay üzerinden.
- `iperf3 -u` (küçük paket) — kayıp/gecikme.
- NekoBox/sing-box SOCKS5 outbound ile gerçek TUN testi.
- Mevcut HTTP proxy regresyonu.

### Süre
1–2 gün (kod + testler).

## 4. Faz 2 — İstemci: tablette TUN

### Seçenek A — Hazır istemci (en hızlı, önerilen)
- Tablet: **NekoBox for Android** (GPL-3.0, GitHub releases) veya **SFA/sing-box**.
- SOCKS5 sunucusu: telefon IP:1080 (kullanıcı/şifre opsiyonel).
- TUN modu açık; UDP destekli.
- VpnShare kodu değişmez; yalnız Faz 1 gerekir.
- Süre: kurulum + test ~1 saat (gerçek WhatsApp/Meet testi kullanıcıyla).

### Seçenek B — VpnShare’e tam istemci modu (tek uygulama)
- `hev-socks5-tunnel` AAR (MIT; tüm ABI; `hev.htproxy.TProxyService`) projeye eklenir; NDK gerekmez (AAR hazır).
- Yeni `VpnShareVpnService`:
  - `VpnService.Builder` ile TUN: `addAddress("10.0.0.2/32")`, `addRoute("0.0.0.0/0")`, DNS `10.0.0.1`, MTU 1500.
  - `ParcelFileDescriptor.fd` → `TProxyStartService(configPath, fd)`.
  - YAML config: `tunnel.mtu`, `tunnel.ipv4`, `socks5.address/port/udp: udp`, timeout.
- UI: “Paylaş” / “Bağlan” modu; telefon IP/port; VPN izni; bağlantı durumu.
- Foreground service + bildirim; Android 10+ VPN izni; tek VPN hakkı.
- Split tunneling: VpnShare’in kendi trafiğini bypass et.
- APK boyutu +~2–3 MB; CI’da AAR paketleme.
- Süre: 3–7 gün (entegrasyon + cihaz testi).

## 5. Faz 3 — Doğrulama

| Test | Beklenen |
|---|---|
| Tablet YouTube/Chrome | Çalışır |
| WhatsApp mesaj gönderme/alma | Çalışır |
| WhatsApp sesli/görüntülü arama | UDP relay ile çalışır |
| Google Meet toplantı | UDP relay ile çalışır |
| DNS (uygulama içi) | Çalışır |
| Ping/ICMP | Çalışmaz (TUN ICMP taşımaz; normal) |
| Pil/hız | Ölçülür; MTU 1500/9000 denenir |
| Telefon VPN açık/kapalı | VPN’li paylaşım doğrulanır |
| Eski HTTP proxy istemcisi | Bozulmaz |

## 6. Riskler

- **UDP relay güvenliği:** LAN’a açık relay; auth şart. `ProxyAuth` bağlanmalı.
- **NAT/timeout:** UDP oturumları; keepalive.
- **Android tek VPN:** tablette başka VPN varsa çakışır.
- **hev-socks5-tunnel uyumluluğu:** AAR hazır ama ABI/16 KB page size/Android sürümü test edilmeli.
- **Termux build:** AAR + Kotlin; NDK gerekmez; CI’da doğrulanmalı.
- **Gerçek test:** WhatsApp/Meet hesap gerektirir; kullanıcıyla yapılır.
- **Performans:** TUN + UDP relay, HTTP proxy’den daha çok CPU/pil; ölçülmeli.

## 7. Öneri

1. **Faz 1’i hemen yap** (sunucu UDP relay). Bu, mevcut HTTP proxy’yi bozmaz; SOCKS5 TCP zaten çalışıyor.
2. Tablet için **NekoBox** ile hızlı doğrulama yap. WhatsApp/Meet çalışırsa:
3. İstersen Faz 2B ile aynı istemciyi VpnShare’e göm; tek uygulama olur.

## 8. Kaynaklar

- hev-socks5-tunnel (MIT, Android AAR + JNI): https://github.com/heiher/hev-socks5-tunnel
- v2rayNG TProxyService entegrasyonu (örnek): https://github.com/2dust/v2rayNG/blob/3d42ac9d/V2rayNG/app/src/main/java/com/v2ray/ang/service/TProxyService.kt
- NekoBox (SOCKS5 UDP + TUN): https://github.com/MatsuriDayo/NekoBoxForAndroid
- RFC 1928 (SOCKS5 UDP ASSOCIATE): https://www.rfc-editor.org/rfc/rfc1928
