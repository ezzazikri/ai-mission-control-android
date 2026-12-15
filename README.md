# AI Mission Control — Android

Aplikasi Android native (Kotlin) untuk mengontrol banyak akun Muse, Claude,
dan ChatGPT dari satu aplikasi. Login dan chat dilakukan **di dalam Room Chat**,
bukan dilempar ke browser luar.

## Fitur

- Tampilan Neon Pill tanpa navigasi bawah: navbar satu baris
  "Mission Control" + tombol titik tiga lingkaran, di bawahnya chip kapsul
  sheet akun yang bisa digeser horizontal (sheet aktif hijau penuh dengan
  penanda ●). Pindah sheet hanya menyembunyikan/menampilkan halaman —
  **tidak reload**, akun pekerja yang tersembunyi tetap hidup dan bisa terus
  mengerjakan tugas di belakang layar selama aplikasi terbuka.
- Sesi login terpisah per akun memakai multi-profile AndroidX WebKit
  (`ProfileStore` / `WebViewCompat.setProfile`), jadi 5–6 akun bisa login
  bersamaan tanpa saling menendang.
- Akun bawaan Muse-1 sampai Muse-5. Tambah akun lewat chip **+ Akun** di
  ujung baris sheet (popup platform Muse/Claude/ChatGPT, label, peran).
- Menu titik tiga di kanan atas: Muat Ulang, Logout Akun Ini, Hapus Akun,
  Tentang (info aplikasi + status sesi terpisah).
- Daftar akun tersimpan lokal di HP.

## Cara instal APK

1. Unduh artifact `AI-Mission-Control-Android` dari tab **Actions** repo ini
   (hasil workflow *Build Android*), ekstrak zip-nya.
2. Kirim `app-debug.apk` ke HP Android (minimal Android 8 / API 26).
3. Buka file APK-nya dan izinkan instal dari sumber ini bila diminta.
4. Buka aplikasi, klik sheet Muse-1, login. Ulangi untuk akun berikutnya.

APK ini build debug (belum ditandatangani untuk Play Store), cukup untuk
pemakaian pribadi.

## Catatan penting

- **Sesi terpisah butuh WebView yang mendukung multi-profile.** Bila muncul
  peringatan "sesi terpisah tidak didukung", perbarui **Android System
  WebView** / Chrome di Play Store, lalu buka lagi aplikasinya. Tanpa itu
  semua akun berbagi satu sesi dan login akun lain bisa menendang akun
  sebelumnya.
- **Background:** akun tersembunyi tetap hidup selama aplikasi terbuka.
  Bila aplikasi ditutup, di-swipe dari recent apps, atau Android menghentikan
  prosesnya demi memori (terutama saat layar mati lama), halaman akun berhenti
  dan akan dimuat ulang saat aplikasi dibuka lagi. Sesi login tetap tersimpan.
- **Memori:** tiap sheet yang sudah dibuka tetap hidup, jadi pemakaian memori
  naik sebanding jumlah akun yang dibuka. Tutup aplikasi bila HP terasa berat.
- Login popup (mis. tombol Google) dibuka di sheet yang sama. Bila suatu
  platform menolak login dari WebView, itu batasan platform tersebut.
- Data login tiap akun tersimpan di profile WebView masing-masing di HP ini.
  Logout/hapus akun membersihkan data akun itu saja.

## Build sendiri

Butuh JDK 17 dan Gradle 8.9 (atau Android Studio):

```bash
gradle assembleDebug
```

Hasilnya di `app/build/outputs/apk/debug/app-debug.apk`.
