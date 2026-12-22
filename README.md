# ESP32 NavMap V4.1 Road-Safe

Ban toi uu an toan di duong & bao ve phan cung:
- Tach rieng luong Ve/GPS va luong Gui TCP (Latest-Frame-Wins -> 0 lag, 0 treo)
- Dung chung 1 SharedTileStore RGB_565 (~9MB RAM) + tu tai truoc ban do doc tuyen vao Disk Cache 50MB
- Bao ve nhiet do pin dien thoai (tu ha nhiet >= 42C, tat UI khi khoa man hinh)
- ESP32 chay 160MHz mat chip, giam xung Wi-Fi 17dBm, Triple-Buffer 36KB, canh bao mat tin hieu sau 4.5s
