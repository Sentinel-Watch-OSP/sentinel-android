package com.samourai.sentinel.util

/**
 * Throwaway testnet wallet in the formats Sparrow exports. Generated once
 * from a random seed that was discarded; nothing here holds funds.
 * Descriptor text and checksums follow drongo's OutputDescriptor, the
 * .txt follows Sparrow's Descriptor.exportWallet, and the UR follows
 * SettingsController.getUROutputDescriptor (crypto-output, origin depth
 * set, no children, parent fingerprint set).
 */
internal object SparrowDescriptorFixtures {
    const val MASTER_FINGERPRINT =
        "59cf6b58"
    const val BIP84_ACCOUNT_XPUB =
        "tpubDC385tNFMbNs1gK1Mh36ut94BS33hCJHgaHtdnR95wTybabH6LQRdzCzW83cBV1Xmcgo1675e5bu3sXMgRPUizaULHCDx5niG7cd3MsX3hq"
    const val BIP84_SETTINGS_DESCRIPTOR =
        "wpkh([59cf6b58/84h/1h/0h]tpubDC385tNFMbNs1gK1Mh36ut94BS33hCJHgaHtdnR95wTybabH6LQRdzCzW83cBV1Xmcgo1675e5bu3sXMgRPUizaULHCDx5niG7cd3MsX3hq/<0;1>/*)#ys3r0mmr"
    const val BIP84_RECEIVE_DESCRIPTOR =
        "wpkh([59cf6b58/84h/1h/0h]tpubDC385tNFMbNs1gK1Mh36ut94BS33hCJHgaHtdnR95wTybabH6LQRdzCzW83cBV1Xmcgo1675e5bu3sXMgRPUizaULHCDx5niG7cd3MsX3hq/0/*)#2eh37vxe"
    const val BIP84_CHANGE_DESCRIPTOR =
        "wpkh([59cf6b58/84h/1h/0h]tpubDC385tNFMbNs1gK1Mh36ut94BS33hCJHgaHtdnR95wTybabH6LQRdzCzW83cBV1Xmcgo1675e5bu3sXMgRPUizaULHCDx5niG7cd3MsX3hq/1/*)#mdjsrekp"
    const val BIP84_EXPORT_TXT =
        "# Receive and change descriptor:\nwpkh([59cf6b58/84h/1h/0h]tpubDC385tNFMbNs1gK1Mh36ut94BS33hCJHgaHtdnR95wTybabH6LQRdzCzW83cBV1Xmcgo1675e5bu3sXMgRPUizaULHCDx5niG7cd3MsX3hq/<0;1>/*)#ys3r0mmr\n\n\n# Receive descriptor:\nwpkh([59cf6b58/84h/1h/0h]tpubDC385tNFMbNs1gK1Mh36ut94BS33hCJHgaHtdnR95wTybabH6LQRdzCzW83cBV1Xmcgo1675e5bu3sXMgRPUizaULHCDx5niG7cd3MsX3hq/0/*)#2eh37vxe\n\n# Change descriptor:\nwpkh([59cf6b58/84h/1h/0h]tpubDC385tNFMbNs1gK1Mh36ut94BS33hCJHgaHtdnR95wTybabH6LQRdzCzW83cBV1Xmcgo1675e5bu3sXMgRPUizaULHCDx5niG7cd3MsX3hq/1/*)#mdjsrekp\n"
    const val BIP84_APOSTROPHE_DESCRIPTOR =
        "wpkh([59cf6b58/84'/1'/0']tpubDC385tNFMbNs1gK1Mh36ut94BS33hCJHgaHtdnR95wTybabH6LQRdzCzW83cBV1Xmcgo1675e5bu3sXMgRPUizaULHCDx5niG7cd3MsX3hq/<0;1>/*)#ncvdr637"
    const val BIP84_NO_ORIGIN_DESCRIPTOR =
        "wpkh(tpubDC385tNFMbNs1gK1Mh36ut94BS33hCJHgaHtdnR95wTybabH6LQRdzCzW83cBV1Xmcgo1675e5bu3sXMgRPUizaULHCDx5niG7cd3MsX3hq/<0;1>/*)#4g66gp2k"
    const val BIP84_FIRST_RECEIVE =
        "tb1q09zpdzz6muf3t7m2xvx39m2328mcach0ruyxqw"
    const val BIP84_FIRST_CHANGE =
        "tb1qj9jqxcx57wemez0r269srcezrpdppnryupm8kh"
    const val BIP84_SHOW_QR_UR =
        "ur:crypto-output/taadmwtaaddlosaowkaxhdclaxzsecskutimmudniohybzfmlywllkprdaismwhkneyklfdljntpcssngwgwjkkgdnaahdcxbzmuhsnbpsrsutesosmngydebwcnbthtemoefnhhecinadfehgynahwzatgmqdasahtaadehoeadaeaoadamtaaddyotadlncsghykadykaeykaocyhktkjehdaxaxaycyadqdaxcyasjlghisjpjlkthskthskkcxfwgagdeteehtwfcsrn"
    const val BIP84_PARENT_FINGERPRINT =
        "01b3031a"
    const val BIP84_ORIGIN_PATH =
        "84h/1h/0h"
    const val BIP49_ACCOUNT_XPUB =
        "tpubDC9WAKksEmjuKghiBMPj244bNn5j7LAnRCnoGEGAWf9sh686fERqG4A3KYFQnPWKvvUZuJ1NRfN9ogcP9KQkseVPLeyT3ranhWsp631DsV9"
    const val BIP49_SETTINGS_DESCRIPTOR =
        "sh(wpkh([59cf6b58/49h/1h/0h]tpubDC9WAKksEmjuKghiBMPj244bNn5j7LAnRCnoGEGAWf9sh686fERqG4A3KYFQnPWKvvUZuJ1NRfN9ogcP9KQkseVPLeyT3ranhWsp631DsV9/<0;1>/*))#zx3saxtw"
    const val BIP49_RECEIVE_DESCRIPTOR =
        "sh(wpkh([59cf6b58/49h/1h/0h]tpubDC9WAKksEmjuKghiBMPj244bNn5j7LAnRCnoGEGAWf9sh686fERqG4A3KYFQnPWKvvUZuJ1NRfN9ogcP9KQkseVPLeyT3ranhWsp631DsV9/0/*))#g0v0zjf5"
    const val BIP49_CHANGE_DESCRIPTOR =
        "sh(wpkh([59cf6b58/49h/1h/0h]tpubDC9WAKksEmjuKghiBMPj244bNn5j7LAnRCnoGEGAWf9sh686fERqG4A3KYFQnPWKvvUZuJ1NRfN9ogcP9KQkseVPLeyT3ranhWsp631DsV9/1/*))#awze6dut"
    const val BIP49_EXPORT_TXT =
        "# Receive and change descriptor:\nsh(wpkh([59cf6b58/49h/1h/0h]tpubDC9WAKksEmjuKghiBMPj244bNn5j7LAnRCnoGEGAWf9sh686fERqG4A3KYFQnPWKvvUZuJ1NRfN9ogcP9KQkseVPLeyT3ranhWsp631DsV9/<0;1>/*))#zx3saxtw\n\n\n# Receive descriptor:\nsh(wpkh([59cf6b58/49h/1h/0h]tpubDC9WAKksEmjuKghiBMPj244bNn5j7LAnRCnoGEGAWf9sh686fERqG4A3KYFQnPWKvvUZuJ1NRfN9ogcP9KQkseVPLeyT3ranhWsp631DsV9/0/*))#g0v0zjf5\n\n# Change descriptor:\nsh(wpkh([59cf6b58/49h/1h/0h]tpubDC9WAKksEmjuKghiBMPj244bNn5j7LAnRCnoGEGAWf9sh686fERqG4A3KYFQnPWKvvUZuJ1NRfN9ogcP9KQkseVPLeyT3ranhWsp631DsV9/1/*))#awze6dut\n"
    const val BIP49_APOSTROPHE_DESCRIPTOR =
        "sh(wpkh([59cf6b58/49'/1'/0']tpubDC9WAKksEmjuKghiBMPj244bNn5j7LAnRCnoGEGAWf9sh686fERqG4A3KYFQnPWKvvUZuJ1NRfN9ogcP9KQkseVPLeyT3ranhWsp631DsV9/<0;1>/*))#w5af89y9"
    const val BIP49_NO_ORIGIN_DESCRIPTOR =
        "sh(wpkh(tpubDC9WAKksEmjuKghiBMPj244bNn5j7LAnRCnoGEGAWf9sh686fERqG4A3KYFQnPWKvvUZuJ1NRfN9ogcP9KQkseVPLeyT3ranhWsp631DsV9/<0;1>/*))#c6jwrzqf"
    const val BIP49_FIRST_RECEIVE =
        "2N3GjzcrogVdYkVcCAX8ZSSGWZGzS3Cfrvc"
    const val BIP49_FIRST_CHANGE =
        "2N5yvg99ZJ6fRZGGAaCi8AFK4Hzygv9n94N"
    const val BIP49_SHOW_QR_UR =
        "ur:crypto-output/taadmhtaadmwtaaddlosaowkaxhdclaxherklfayfxhtreoydmrswedwgrrdswuybsurhsuoamcyndrtiytpjotlgypabwdeaahdcxtnpflopecapedwjplthhynzckblbihdakoentspsasbswklgonioglgdtbidjpwzahtaadehoeadaeaoadamtaaddyotadlncsehykadykaeykaocyhktkjehdaxaxaycybepkmtnlasjlghisjpjlkthskthskkcxfwgagdeeesclfgfxbs"
    const val BIP44_ACCOUNT_XPUB =
        "tpubDDuD2ZYUKqh4PebiNmjND9twjG56vB7YWonrcJxLWXkt3r7Gd4338dHugK3hpTQDRqrc19GLycWe6jXfL6AMP9Qt4JwZNDwVs87hiWerWMk"
    const val BIP44_SETTINGS_DESCRIPTOR =
        "pkh([59cf6b58/44h/1h/0h]tpubDDuD2ZYUKqh4PebiNmjND9twjG56vB7YWonrcJxLWXkt3r7Gd4338dHugK3hpTQDRqrc19GLycWe6jXfL6AMP9Qt4JwZNDwVs87hiWerWMk/<0;1>/*)#e36uwtc0"
    const val BIP44_RECEIVE_DESCRIPTOR =
        "pkh([59cf6b58/44h/1h/0h]tpubDDuD2ZYUKqh4PebiNmjND9twjG56vB7YWonrcJxLWXkt3r7Gd4338dHugK3hpTQDRqrc19GLycWe6jXfL6AMP9Qt4JwZNDwVs87hiWerWMk/0/*)#8ngxyuy2"
    const val BIP44_CHANGE_DESCRIPTOR =
        "pkh([59cf6b58/44h/1h/0h]tpubDDuD2ZYUKqh4PebiNmjND9twjG56vB7YWonrcJxLWXkt3r7Gd4338dHugK3hpTQDRqrc19GLycWe6jXfL6AMP9Qt4JwZNDwVs87hiWerWMk/1/*)#k8d8ef5j"
    const val BIP44_EXPORT_TXT =
        "# Receive and change descriptor:\npkh([59cf6b58/44h/1h/0h]tpubDDuD2ZYUKqh4PebiNmjND9twjG56vB7YWonrcJxLWXkt3r7Gd4338dHugK3hpTQDRqrc19GLycWe6jXfL6AMP9Qt4JwZNDwVs87hiWerWMk/<0;1>/*)#e36uwtc0\n\n\n# Receive descriptor:\npkh([59cf6b58/44h/1h/0h]tpubDDuD2ZYUKqh4PebiNmjND9twjG56vB7YWonrcJxLWXkt3r7Gd4338dHugK3hpTQDRqrc19GLycWe6jXfL6AMP9Qt4JwZNDwVs87hiWerWMk/0/*)#8ngxyuy2\n\n# Change descriptor:\npkh([59cf6b58/44h/1h/0h]tpubDDuD2ZYUKqh4PebiNmjND9twjG56vB7YWonrcJxLWXkt3r7Gd4338dHugK3hpTQDRqrc19GLycWe6jXfL6AMP9Qt4JwZNDwVs87hiWerWMk/1/*)#k8d8ef5j\n"
    const val BIP44_APOSTROPHE_DESCRIPTOR =
        "pkh([59cf6b58/44'/1'/0']tpubDDuD2ZYUKqh4PebiNmjND9twjG56vB7YWonrcJxLWXkt3r7Gd4338dHugK3hpTQDRqrc19GLycWe6jXfL6AMP9Qt4JwZNDwVs87hiWerWMk/<0;1>/*)#f2r8krz6"
    const val BIP44_NO_ORIGIN_DESCRIPTOR =
        "pkh(tpubDDuD2ZYUKqh4PebiNmjND9twjG56vB7YWonrcJxLWXkt3r7Gd4338dHugK3hpTQDRqrc19GLycWe6jXfL6AMP9Qt4JwZNDwVs87hiWerWMk/<0;1>/*)#5stcsqcf"
    const val BIP44_FIRST_RECEIVE =
        "mjacDHiCchspDorF2c32vSUbJmHDpGHEYW"
    const val BIP44_FIRST_CHANGE =
        "moJPmVY3hiPzMMrB1aZtySs1F1zPBwZrX5"
    const val BIP44_SHOW_QR_UR =
        "ur:crypto-output/taadmutaaddlosaowkaxhdclaojoyngetburaefdfywdltwlzsdwmtzedriobturwdgldentiejljzjnemgwahdssoaahdcxmhlocavsoeemnnoyfgplvtcyskemmschmhwsckjkclfnwebsjnwzplqdwdbeectbahtaadehoeadaeaoadamtaaddyotadlncsdwykadykaeykaocyhktkjehdaxaxaycyzmfngmtoasjlghisjpjlkthskthskkcxfwgagdeeeeoxloleid"
    const val BIP86_ACCOUNT_XPUB =
        "tpubDCbmR7Jxh3nKkZ4b9oq5aQrhoY88PV54XrGDwaY2owiGmdBa7HvE6pohkJ632fxriQ5bM6Ran8V6k7NhsTYDRuVZjihwxMUo4PsUErQijpr"
    const val BIP86_SETTINGS_DESCRIPTOR =
        "tr([59cf6b58/86h/1h/0h]tpubDCbmR7Jxh3nKkZ4b9oq5aQrhoY88PV54XrGDwaY2owiGmdBa7HvE6pohkJ632fxriQ5bM6Ran8V6k7NhsTYDRuVZjihwxMUo4PsUErQijpr/<0;1>/*)#p26h7n4n"
    // Bitcoin Core listdescriptors shape: BIP44/49/84/86, receive and change.
    const val CORE_LISTDESCRIPTORS_JSON =
        "{\"wallet_name\":\"throwaway\",\"descriptors\":[{\"desc\":\"wpkh([59cf6b58/84h/1h/0h]tpubDC385tNFMbNs1gK1Mh36ut94BS33hCJHgaHtdnR95wTybabH6LQRdzCzW83cBV1Xmcgo1675e5bu3sXMgRPUizaULHCDx5niG7cd3MsX3hq/0/*)#2eh37vxe\",\"timestamp\":1733700000,\"active\":true,\"internal\":false,\"range\":[0,999],\"next\":0},{\"desc\":\"wpkh([59cf6b58/84h/1h/0h]tpubDC385tNFMbNs1gK1Mh36ut94BS33hCJHgaHtdnR95wTybabH6LQRdzCzW83cBV1Xmcgo1675e5bu3sXMgRPUizaULHCDx5niG7cd3MsX3hq/1/*)#mdjsrekp\",\"timestamp\":1733700000,\"active\":true,\"internal\":true,\"range\":[0,999],\"next\":0},{\"desc\":\"sh(wpkh([59cf6b58/49h/1h/0h]tpubDC9WAKksEmjuKghiBMPj244bNn5j7LAnRCnoGEGAWf9sh686fERqG4A3KYFQnPWKvvUZuJ1NRfN9ogcP9KQkseVPLeyT3ranhWsp631DsV9/0/*))#g0v0zjf5\",\"timestamp\":1733700000,\"active\":true,\"internal\":false,\"range\":[0,999],\"next\":0},{\"desc\":\"sh(wpkh([59cf6b58/49h/1h/0h]tpubDC9WAKksEmjuKghiBMPj244bNn5j7LAnRCnoGEGAWf9sh686fERqG4A3KYFQnPWKvvUZuJ1NRfN9ogcP9KQkseVPLeyT3ranhWsp631DsV9/1/*))#awze6dut\",\"timestamp\":1733700000,\"active\":true,\"internal\":true,\"range\":[0,999],\"next\":0},{\"desc\":\"pkh([59cf6b58/44h/1h/0h]tpubDDuD2ZYUKqh4PebiNmjND9twjG56vB7YWonrcJxLWXkt3r7Gd4338dHugK3hpTQDRqrc19GLycWe6jXfL6AMP9Qt4JwZNDwVs87hiWerWMk/0/*)#8ngxyuy2\",\"timestamp\":1733700000,\"active\":true,\"internal\":false,\"range\":[0,999],\"next\":0},{\"desc\":\"pkh([59cf6b58/44h/1h/0h]tpubDDuD2ZYUKqh4PebiNmjND9twjG56vB7YWonrcJxLWXkt3r7Gd4338dHugK3hpTQDRqrc19GLycWe6jXfL6AMP9Qt4JwZNDwVs87hiWerWMk/1/*)#k8d8ef5j\",\"timestamp\":1733700000,\"active\":true,\"internal\":true,\"range\":[0,999],\"next\":0},{\"desc\":\"tr([59cf6b58/86h/1h/0h]tpubDCbmR7Jxh3nKkZ4b9oq5aQrhoY88PV54XrGDwaY2owiGmdBa7HvE6pohkJ632fxriQ5bM6Ran8V6k7NhsTYDRuVZjihwxMUo4PsUErQijpr/0/*)#vx7c49m6\",\"timestamp\":1733700000,\"active\":true,\"internal\":false,\"range\":[0,999],\"next\":0},{\"desc\":\"tr([59cf6b58/86h/1h/0h]tpubDCbmR7Jxh3nKkZ4b9oq5aQrhoY88PV54XrGDwaY2owiGmdBa7HvE6pohkJ632fxriQ5bM6Ran8V6k7NhsTYDRuVZjihwxMUo4PsUErQijpr/1/*)#ajmegstz\",\"timestamp\":1733700000,\"active\":true,\"internal\":true,\"range\":[0,999],\"next\":0}]}"
}
