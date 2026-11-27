# RedmiGateway Android — Design Charter

- **Konu / İzleyici / Ekranın İşi:** Tek el kullanımına uygun, Google Phone & Samsung One UI düzeyinde sade, sakin, güvenilir günlük telefon ve çağrı arayüzü (Son Aramalar, Kişiler, Mesajlar, Tuş Takımı, Canlı Çağrı Ekranı).
- **Renk Token'ları (DayNight + Sabit Koyu Çağrı Yüzeyi — bileşenlerde ham hex YASAK):**
  - Zemin: `bg_void` (`#F5F7F8` açık / `#10161B` koyu) · Çağrı zemini: `call_surface_bg` (`#0F1419`)
  - Yüzey / Kart: `bg_card` (`#FFFFFF` / `#192127`) · `pb_surface_variant` (`#EDF0F3` / `#243039`) · `call_surface_card` (`#192127`) · `call_btn_bg` (`#243039`) · `call_btn_active_bg` (`#F0F3F4`)
  - Ayırıcı: `pb_divider` (`#E6EAEE` / `#2A353E`)
  - Metin: `text_primary` (`#18232C` / `#F0F3F4`) · `text_secondary` (`#55636E` / `#B3BEC5`) · `call_text_primary` (`#F0F3F4`) · `call_text_secondary` (`#9BA8B4`)
  - Semantik Aksan: `accent` (`#2356A8` / `#91B8FA`), `pb_call_green` / `call_answer` (`#1E9E4F`), `call_decline` (`#D93025`), `status_bad` (`#B42318` / `#FF9A8F`), `status_attention` (`#945D00` / `#F7C36B`)
- **Tipografi:** Sistem `sans-serif` + `sans-serif-medium`. Ölçek: `12 / 14 / 16 / 20 / 28 / 32 sp`. Çağrı süresi, saat ve tuş takımında zorunlu `fontFeatureSettings = "tnum"` (tabular-nums).
- **Layout & Geometri:** 4dp tabanlı tek ritim (`16dp` kenar boşluğu, `76dp` satır yüksekliği, `≥48dp` tüm dokunma hedefleri). Katı 3 değer köşe yarıçapı ölçeği: `16dp` (çekmece/kart, iç hücre eşmerkezli `12dp`), `24dp` (alt sayfa / çip / hap), `999dp` (avatar & dairesel çağrı butonları).
- **Hiyerarşi:**
  1. Son Aramalar: Üstte `Tümü / Cevapsız` filtre çipleri → ardışık aramaları `İsim (N)` gruplayan temiz liste → tek dokunuşta yumuşak açılan 4'lü çekmece (`Ara`, `Mesaj`, `Kaydet/Kişi`, `Kopyala`) + sağda `(i)` detay alt sayfası.
  2. Kişiler: Arama çubuğu + sağ kenar Türkçe `A–Z` hızlı kaydırma şeridi + kaydırırken başparmak yanında harf balonu.
  3. Çağrı Ekranı (`CallActivity`): Üstte sakin durum + tabular sayaç hapı → ortada avatar (baş harf paletli veya fotoğraf) + 32sp arayan adı + 16sp numara → altta yüksek kontrast aktif/pasif durumlu 64dp dairesel kontroller + 72dp kırmızı kapatma.
- **Hatırlanacak Tek Şey:** Sakin, neon/gradient'siz donanım ciddiyeti + yanlışlıkla aramayı imkânsız kılan yumuşak çekmece.
- **Yasaklar:**
  1. Neon/glow/glassmorphism gradient arka plan (`bg_call_gradient`, `bg_glass_pill`, `neon_sky`, `neon_amber`) YASAK.
  2. XML/Kotlin bileşenlerinde ham hex renk gömmek YASAK (tüm renkler `@color/...` token'ından).
  3. Emoji ikon YASAK (yalnız vektör drawable).
  4. Satıra tek dokunuşta doğrudan arama YASAK.
  5. Tuş takımı/klavye basışlarında geciktirici animasyon YASAK.
- **Motion Bütçesi (2 amaçlı an, reduced-motion uyumlu):**
  1. Satır çekmecesi açılış/kapanış: `200ms`, `PathInterpolator(0.23f, 1f, 0.32f, 1f)` yükseklik + opaklık (sistem animasyon ölçeğine saygılı).
  2. Çağrı dairesel buton basış geri bildirimi: `0.96f` ölçek (`100ms`), `A–Z` harf balonu `120ms` opaklık.
- **Erişilebilirlik Tabanı:** WCAG 2.2 AA (`≥4.5:1` metin, `≥3:1` kontrol), tüm hedefler `≥48dp`, `contentDescription` eksiksiz, `Settings.Global.ANIMATOR_DURATION_SCALE == 0` iken anında geçiş.
