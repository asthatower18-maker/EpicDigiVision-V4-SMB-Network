# Epic DigiVision – Windows SMB Network Folder (V4 work-in-progress)

This update adds an Android-native SMB2/SMB3 browser for Windows shared folders. On Android, the **Open Folder** buttons now open the SMB network browser. The selected share folder is scanned recursively for `.plt`, `.hpgl`, `.hpg`, and `.zip` files and passed to the existing DigiVision file-loading pipeline. The Windows/browser HTML flow remains available when running outside the Android bridge.

## Windows 11 PC setup

1. Create a folder, for example `D:\Epic PLT Files`.
2. Right-click it → **Properties** → **Sharing** → **Advanced Sharing**.
3. Enable **Share this folder** and set the share name to `EpicPLT`.
4. In **Permissions**, grant the dedicated Windows user **Read** access. In the folder's **Security** tab, also grant that user **Read & execute**, **List folder contents**, and **Read**.
5. Use a Windows account with a password. Avoid enabling anonymous/Everyone write access.
6. Enable **Network discovery** and **File and printer sharing** for the office Private network profile. Allow SMB file sharing through Windows Defender Firewall on the Private profile only.
7. Find the PC's IPv4 address with `ipconfig`. Example: `192.168.1.100`. Prefer a DHCP reservation/static address.
8. Confirm another PC can open `\\192.168.1.100\EpicPLT` before configuring the TVs.

## Android TV use

1. Connect the TV and Windows PC to the same office LAN/Wi-Fi network (same reachable subnet/VLAN).
2. Open DigiVision and choose **Open Folder**.
3. Enter the Windows PC IP, share name (`EpicPLT`), Windows username and password. For a local Windows account, enter the Windows PC name as the domain (for this setup: `CIPL-003355`) and the username separately (`saifulbappy`). If the account is a Microsoft account or domain account, its authentication format may differ.
4. Select **Test Connection** first if desired, then **Connect & Browse**.
5. Browse to the folder containing the PLT files and choose **Use This Folder**. DigiVision reads the supported files from that folder and its subfolders.
6. Repeat the connection setup on each TV. All TVs read the same central files; no file copying to each TV is required.

The app saves the server IP, share, username and domain on the TV. For security, it does **not** save the Windows password; enter it again when reconnecting.

## Notes / limitations

- This implementation uses SMB2/SMB3 through SMBJ; it does not use Android's system DocumentsUI picker.
- The current implementation reads supported files into memory before handing them to the existing HTML viewer. For very large folders or very large PLT/ZIP files, select a narrower subfolder to reduce memory use.
- Keep the shared folder read-only for TV accounts. Use a dedicated Windows account with read-only permissions.
- SMB is intended for a trusted office LAN. Do not expose TCP port 445 to the public internet.
- Build using the included GitHub Actions workflow (`Build DigiVision Android APK`) or Android Studio with JDK 17 and Gradle 8.7.


## Configuration for the reported office server

- Server IP: `172.24.6.138`
- Share: `EpicPLT`
- Username: `saifulbappy`
- Domain / PC name: `CIPL-003355`
- Password: enter privately on the TV; do not store it in source code or share it in messages.

The Test Connection dialog displays the exception type and nested cause to help diagnose SMB authentication, network, or share-name failures.
