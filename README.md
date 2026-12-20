# App Học Thuộc Song Ngữ v13 (Android APK - Chạy Ngầm)

Bọc toàn bộ tính năng bản v13 (Song ngữ 3 tầng, phân tích bộ thủ & thiên bàng, tập viết nét, flashcard, tô màu Pinyin...) vào ứng dụng Android Native kết hợp **TextToSpeech chạy trong Foreground Service** để đọc ngầm ổn định khi tắt màn hình hoặc dùng app khác.

## Cách tự xuất file `.apk` bằng GitHub Actions (không cần cài Android Studio)
1. Tạo 1 repository mới trên GitHub (để Public hoặc Private đều được).
2. Giải nén file zip này rồi tải toàn bộ thư mục/tệp bên trong (kể cả thư mục `.github`) lên nhánh `main` của repository.
3. Vào tab **Actions** trên GitHub -> chọn workflow **Build Android APK** -> chờ khoảng 2–3 phút build xong.
4. Kéo xuống mục **Artifacts** -> tải `HocThuocSongNgu-v13-APK` -> giải nén lấy `app-debug.apk` và cài vào điện thoại.

## Lưu ý để chạy ngầm bền nhất trên Android
- Vào **Cài đặt máy -> Ứng dụng -> Học Thuộc Song Ngữ -> Pin -> Không hạn chế (Unrestricted)**.
- Đảm bảo máy đã tải gói giọng đọc Tiếng Việt và Tiếng Trung trong **Cài đặt -> Trợ năng / Hệ thống -> Chuyển văn bản thành giọng nói (Google Speech Services)**.
