use std::collections::{BTreeMap, HashMap};
use std::path::{Path, PathBuf};

use aes::Aes128;
use cbc::cipher::{block_padding::Pkcs7, BlockDecryptMut, BlockEncryptMut, KeyIvInit};
use quick_xml::events::{BytesStart, Event};
use quick_xml::Reader;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use uuid::Uuid;
use zeroize::{Zeroize, Zeroizing};

use pacer_core::{
    CapabilityFlags, ConnectionFingerprint, ConnectionMode, ConnectionProfile, CoreError,
    CoreResult, DbEngineType, DirectConfig, EnvLevel, SshTunnelConfig, SslConfig,
};

use crate::jdbc::{
    build_jdbc_url, is_sensitive_property_key, parse_connection_url, sanitize_connection_url,
    strip_sensitive_driver_properties,
};

const MAX_COMPETITOR_DISCOVERY_BYTES: u64 = 16 * 1024 * 1024;
const NAVICAT_V11_PASSPHRASE: &[u8] = b"3DC5CA39";
const NAVICAT_V12_AES_KEY: &[u8; 16] = b"libcckeylibcckey";
const NAVICAT_V12_AES_IV: &[u8; 16] = b"libcciv libcciv ";

type Aes128CbcDec = cbc::Decryptor<Aes128>;
type Aes128CbcEnc = cbc::Encryptor<Aes128>;

/// Source format identifier matching `CompetitorSourceType` in `ui/src/api/ipc.ts`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum CompetitorSourceType {
    NavicatNcx,
    DatagripXml,
    TableplusJson,
    HeidisqlTxt,
    EnvOrDsn,
}

impl CompetitorSourceType {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::NavicatNcx => "navicat_ncx",
            Self::DatagripXml => "datagrip_xml",
            Self::TableplusJson => "tableplus_json",
            Self::HeidisqlTxt => "heidisql_txt",
            Self::EnvOrDsn => "env_or_dsn",
        }
    }
}

/// Discovered local third-party database client configuration candidate (`CompetitorConfigCandidateDto`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CompetitorConfigCandidateDto {
    pub source_type: CompetitorSourceType,
    pub label: String,
    pub file_path: String,
    pub size_bytes: u64,
    pub detected_count_hint: usize,
}

/// Single parsed connection profile together with an isolated `Zeroizing<String>` password.
/// Plaintext passwords are NEVER placed inside `profile`.
#[derive(Debug, Clone)]
pub struct ParsedCompetitorConnection {
    pub profile: ConnectionProfile,
    pub password: Option<Zeroizing<String>>,
    pub source_type: CompetitorSourceType,
    pub warnings: Vec<String>,
}

/// Outcome of parsing a competitor configuration file or pasted snippet.
#[derive(Debug, Clone, Default)]
pub struct CompetitorParseBatch {
    pub connections: Vec<ParsedCompetitorConnection>,
    pub skipped_count: usize,
    pub warnings: Vec<String>,
}

// ============================================================================
// Pure-Rust SHA-1 (FIPS 180-4) & Blowfish (Schneier) for Navicat 11
// ============================================================================

const BLOWFISH_ORIG_P: [u32; 18] = [
    0x243f6a88, 0x85a308d3, 0x13198a2e, 0x03707344, 0xa4093822, 0x299f31d0,
    0x082efa98, 0xec4e6c89, 0x452821e6, 0x38d01377, 0xbe5466cf, 0x34e90c6c,
    0xc0ac29b7, 0xc97c50dd, 0x3f84d5b5, 0xb5470917, 0x9216d5d9, 0x8979fb1b,
];

const BLOWFISH_ORIG_S: [[u32; 256]; 4] = [
    [
        0xd1310ba6, 0x98dfb5ac, 0x2ffd72db, 0xd01adfb7, 0xb8e1afed, 0x6a267e96, 0xba7c9045, 0xf12c7f99,
        0x24a19947, 0xb3916cf7, 0x0801f2e2, 0x858efc16, 0x636920d8, 0x71574e69, 0xa458fea3, 0xf4933d7e,
        0x0d95748f, 0x728eb658, 0x718bcd58, 0x82154aee, 0x7b54a41d, 0xc25a59b5, 0x9c30d539, 0x2af26013,
        0xc5d1b023, 0x286085f0, 0xca417918, 0xb8db38ef, 0x8e79dcb0, 0x603a180e, 0x6c9e0e8b, 0xb01e8a3e,
        0xd71577c1, 0xbd314b27, 0x78af2fda, 0x55605c60, 0xe65525f3, 0xaa55ab94, 0x57489862, 0x63e81440,
        0x55ca396a, 0x2aab10b6, 0xb4cc5c34, 0x1141e8ce, 0xa15486af, 0x7c72e993, 0xb3ee1411, 0x636fbc2a,
        0x2ba9c55d, 0x741831f6, 0xce5c3e16, 0x9b87931e, 0xafd6ba33, 0x6c24cf5c, 0x7a325381, 0x28958677,
        0x3b8f4898, 0x6b4bb9af, 0xc4bfe81b, 0x66282193, 0x61d809cc, 0xfb21a991, 0x487cac60, 0x5dec8032,
        0xef845d5d, 0xe98575b1, 0xdc262302, 0xeb651b88, 0x23893e81, 0xd396acc5, 0x0f6d6ff3, 0x83f44239,
        0x2e0b4482, 0xa4842004, 0x69c8f04a, 0x9e1f9b5e, 0x21c66842, 0xf6e96c9a, 0x670c9c61, 0xabd388f0,
        0x6a51a0d2, 0xd8542f68, 0x960fa728, 0xab5133a3, 0x6eef0b6c, 0x137a3be4, 0xba3bf050, 0x7efb2a98,
        0xa1f1651d, 0x39af0176, 0x66ca593e, 0x82430e88, 0x8cee8619, 0x456f9fb4, 0x7d84a5c3, 0x3b8b5ebe,
        0xe06f75d8, 0x85c12073, 0x401a449f, 0x56c16aa6, 0x4ed3aa62, 0x363f7706, 0x1bfedf72, 0x429b023d,
        0x37d0d724, 0xd00a1248, 0xdb0fead3, 0x49f1c09b, 0x075372c9, 0x80991b7b, 0x25d479d8, 0xf6e8def7,
        0xe3fe501a, 0xb6794c3b, 0x976ce0bd, 0x04c006ba, 0xc1a94fb6, 0x409f60c4, 0x5e5c9ec2, 0x196a2463,
        0x68fb6faf, 0x3e6c53b5, 0x1339b2eb, 0x3b52ec6f, 0x6dfc511f, 0x9b30952c, 0xcc814544, 0xaf5ebd09,
        0xbee3d004, 0xde334afd, 0x660f2807, 0x192e4bb3, 0xc0cba857, 0x45c8740f, 0xd20b5f39, 0xb9d3fbdb,
        0x5579c0bd, 0x1a60320a, 0xd6a100c6, 0x402c7279, 0x679f25fe, 0xfb1fa3cc, 0x8ea5e9f8, 0xdb3222f8,
        0x3c7516df, 0xfd616b15, 0x2f501ec8, 0xad0552ab, 0x323db5fa, 0xfd238760, 0x53317b48, 0x3e00df82,
        0x9e5c57bb, 0xca6f8ca0, 0x1a87562e, 0xdf1769db, 0xd542a8f6, 0x287effc3, 0xac6732c6, 0x8c4f5573,
        0x695b27b0, 0xbbca58c8, 0xe1ffa35d, 0xb8f011a0, 0x10fa3d98, 0xfd2183b8, 0x4afcb56c, 0x2dd1d35b,
        0x9a53e479, 0xb6f84565, 0xd28e49bc, 0x4bfb9790, 0xe1ddf2da, 0xa4cb7e33, 0x62fb1341, 0xcee4c6e8,
        0xef20cada, 0x36774c01, 0xd07e9efe, 0x2bf11fb4, 0x95dbda4d, 0xae909198, 0xeaad8e71, 0x6b93d5a0,
        0xd08ed1d0, 0xafc725e0, 0x8e3c5b2f, 0x8e7594b7, 0x8ff6e2fb, 0xf2122b64, 0x8888b812, 0x900df01c,
        0x4fad5ea0, 0x688fc31c, 0xd1cff191, 0xb3a8c1ad, 0x2f2f2218, 0xbe0e1777, 0xea752dfe, 0x8b021fa1,
        0xe5a0cc0f, 0xb56f74e8, 0x18acf3d6, 0xce89e299, 0xb4a84fe0, 0xfd13e0b7, 0x7cc43b81, 0xd2ada8d9,
        0x165fa266, 0x80957705, 0x93cc7314, 0x211a1477, 0xe6ad2065, 0x77b5fa86, 0xc75442f5, 0xfb9d35cf,
        0xebcdaf0c, 0x7b3e89a0, 0xd6411bd3, 0xae1e7e49, 0x00250e2d, 0x2071b35e, 0x226800bb, 0x57b8e0af,
        0x2464369b, 0xf009b91e, 0x5563911d, 0x59dfa6aa, 0x78c14389, 0xd95a537f, 0x207d5ba2, 0x02e5b9c5,
        0x83260376, 0x6295cfa9, 0x11c81968, 0x4e734a41, 0xb3472dca, 0x7b14a94a, 0x1b510052, 0x9a532915,
        0xd60f573f, 0xbc9bc6e4, 0x2b60a476, 0x81e67400, 0x08ba6fb5, 0x571be91f, 0xf296ec6b, 0x2a0dd915,
        0xb6636521, 0xe7b9f9b6, 0xff34052e, 0xc5855664, 0x53b02d5d, 0xa99f8fa1, 0x08ba4799, 0x6e85076a,
    ],
    [
        0x4b7a70e9, 0xb5b32944, 0xdb75092e, 0xc4192623, 0xad6ea6b0, 0x49a7df7d, 0x9cee60b8, 0x8fedb266,
        0xecaa8c71, 0x699a17ff, 0x5664526c, 0xc2b19ee1, 0x193602a5, 0x75094c29, 0xa0591340, 0xe4183a3e,
        0x3f54989a, 0x5b429d65, 0x6b8fe4d6, 0x99f73fd6, 0xa1d29c07, 0xefe830f5, 0x4d2d38e6, 0xf0255dc1,
        0x4cdd2086, 0x8470eb26, 0x6382e9c6, 0x021ecc5e, 0x09686b3f, 0x3ebaefc9, 0x3c971814, 0x6b6a70a1,
        0x687f3584, 0x52a0e286, 0xb79c5305, 0xaa500737, 0x3e07841c, 0x7fdeae5c, 0x8e7d44ec, 0x5716f2b8,
        0xb03ada37, 0xf0500c0d, 0xf01c1f04, 0x0200b3ff, 0xae0cf51a, 0x3cb574b2, 0x25837a58, 0xdc0921bd,
        0xd19113f9, 0x7ca92ff6, 0x94324773, 0x22f54701, 0x3ae5e581, 0x37c2dadc, 0xc8b57634, 0x9af3dda7,
        0xa9446146, 0x0fd0030e, 0xecc8c73e, 0xa4751e41, 0xe238cd99, 0x3bea0e2f, 0x3280bba1, 0x183eb331,
        0x4e548b38, 0x4f6db908, 0x6f420d03, 0xf60a04bf, 0x2cb81290, 0x24977c79, 0x5679b072, 0xbcaf89af,
        0xde9a771f, 0xd9930810, 0xb38bae12, 0xdccf3f2e, 0x5512721f, 0x2e6b7124, 0x501adde6, 0x9f84cd87,
        0x7a584718, 0x7408da17, 0xbc9f9abc, 0xe94b7d8c, 0xec7aec3a, 0xdb851dfa, 0x63094366, 0xc464c3d2,
        0xef1c1847, 0x3215d908, 0xdd433b37, 0x24c2ba16, 0x12a14d43, 0x2a65c451, 0x50940002, 0x133ae4dd,
        0x71dff89e, 0x10314e55, 0x81ac77d6, 0x5f11199b, 0x043556f1, 0xd7a3c76b, 0x3c11183b, 0x5924a509,
        0xf28fe6ed, 0x97f1fbfa, 0x9ebabf2c, 0x1e153c6e, 0x86e34570, 0xeae96fb1, 0x860e5e0a, 0x5a3e2ab3,
        0x771fe71c, 0x4e3d06fa, 0x2965dcb9, 0x99e71d0f, 0x803e89d6, 0x5266c825, 0x2e4cc978, 0x9c10b36a,
        0xc6150eba, 0x94e2ea78, 0xa5fc3c53, 0x1e0a2df4, 0xf2f74ea7, 0x361d2b3d, 0x1939260f, 0x19c27960,
        0x5223a708, 0xf71312b6, 0xebadfe6e, 0xeac31f66, 0xe3bc4595, 0xa67bc883, 0xb17f37d1, 0x018cff28,
        0xc332ddef, 0xbe6c5aa5, 0x65582185, 0x68ab9802, 0xeecea50f, 0xdb2f953b, 0x2aef7dad, 0x5b6e2f84,
        0x1521b628, 0x29076170, 0xecdd4775, 0x619f1510, 0x13cca830, 0xeb61bd96, 0x0334fe1e, 0xaa0363cf,
        0xb5735c90, 0x4c70a239, 0xd59e9e0b, 0xcbaade14, 0xeecc86bc, 0x60622ca7, 0x9cab5cab, 0xb2f3846e,
        0x648b1eaf, 0x19bdf0ca, 0xa02369b9, 0x655abb50, 0x40685a32, 0x3c2ab4b3, 0x319ee9d5, 0xc021b8f7,
        0x9b540b19, 0x875fa099, 0x95f7997e, 0x623d7da8, 0xf837889a, 0x97e32d77, 0x11ed935f, 0x16681281,
        0x0e358829, 0xc7e61fd6, 0x96dedfa1, 0x7858ba99, 0x57f584a5, 0x1b227263, 0x9b83c3ff, 0x1ac24696,
        0xcdb30aeb, 0x532e3054, 0x8fd948e4, 0x6dbc3128, 0x58ebf2ef, 0x34c6ffea, 0xfe28ed61, 0xee7c3c73,
        0x5d4a14d9, 0xe864b7e3, 0x42105d14, 0x203e13e0, 0x45eee2b6, 0xa3aaabea, 0xdb6c4f15, 0xfacb4fd0,
        0xc742f442, 0xef6abbb5, 0x654f3b1d, 0x41cd2105, 0xd81e799e, 0x86854dc7, 0xe44b476a, 0x3d816250,
        0xcf62a1f2, 0x5b8d2646, 0xfc8883a0, 0xc1c7b6a3, 0x7f1524c3, 0x69cb7492, 0x47848a0b, 0x5692b285,
        0x095bbf00, 0xad19489d, 0x1462b174, 0x23820e00, 0x58428d2a, 0x0c55f5ea, 0x1dadf43e, 0x233f7061,
        0x3372f092, 0x8d937e41, 0xd65fecf1, 0x6c223bdb, 0x7cde3759, 0xcbee7460, 0x4085f2a7, 0xce77326e,
        0xa6078084, 0x19f8509e, 0xe8efd855, 0x61d99735, 0xa969a7aa, 0xc50c06c2, 0x5a04abfc, 0x800bcadc,
        0x9e447a2e, 0xc3453484, 0xfdd56705, 0x0e1e9ec9, 0xdb73dbd3, 0x105588cd, 0x675fda79, 0xe3674340,
        0xc5c43465, 0x713e38d8, 0x3d28f89e, 0xf16dff20, 0x153e21e7, 0x8fb03d4a, 0xe6e39f2b, 0xdb83adf7,
    ],
    [
        0xe93d5a68, 0x948140f7, 0xf64c261c, 0x94692934, 0x411520f7, 0x7602d4f7, 0xbcf46b2e, 0xd4a20068,
        0xd4082471, 0x3320f46a, 0x43b7d4b7, 0x500061af, 0x1e39f62e, 0x97244546, 0x14214f74, 0xbf8b8840,
        0x4d95fc1d, 0x96b591af, 0x70f4ddd3, 0x66a02f45, 0xbfbc09ec, 0x03bd9785, 0x7fac6dd0, 0x31cb8504,
        0x96eb27b3, 0x55fd3941, 0xda2547e6, 0xabca0a9a, 0x28507825, 0x530429f4, 0x0a2c86da, 0xe9b66dfb,
        0x68dc1462, 0xd7486900, 0x680ec0a4, 0x27a18dee, 0x4f3ffea2, 0xe887ad8c, 0xb58ce006, 0x7af4d6b6,
        0xaace1e7c, 0xd3375fec, 0xce78a399, 0x406b2a42, 0x20fe9e35, 0xd9f385b9, 0xee39d7ab, 0x3b124e8b,
        0x1dc9faf7, 0x4b6d1856, 0x26a36631, 0xeae397b2, 0x3a6efa74, 0xdd5b4332, 0x6841e7f7, 0xca7820fb,
        0xfb0af54e, 0xd8feb397, 0x454056ac, 0xba489527, 0x55533a3a, 0x20838d87, 0xfe6ba9b7, 0xd096954b,
        0x55a867bc, 0xa1159a58, 0xcca92963, 0x99e1db33, 0xa62a4a56, 0x3f3125f9, 0x5ef47e1c, 0x9029317c,
        0xfdf8e802, 0x04272f70, 0x80bb155c, 0x05282ce3, 0x95c11548, 0xe4c66d22, 0x48c1133f, 0xc70f86dc,
        0x07f9c9ee, 0x41041f0f, 0x404779a4, 0x5d886e17, 0x325f51eb, 0xd59bc0d1, 0xf2bcc18f, 0x41113564,
        0x257b7834, 0x602a9c60, 0xdff8e8a3, 0x1f636c1b, 0x0e12b4c2, 0x02e1329e, 0xaf664fd1, 0xcad18115,
        0x6b2395e0, 0x333e92e1, 0x3b240b62, 0xeebeb922, 0x85b2a20e, 0xe6ba0d99, 0xde720c8c, 0x2da2f728,
        0xd0127845, 0x95b794fd, 0x647d0862, 0xe7ccf5f0, 0x5449a36f, 0x877d48fa, 0xc39dfd27, 0xf33e8d1e,
        0x0a476341, 0x992eff74, 0x3a6f6eab, 0xf4f8fd37, 0xa812dc60, 0xa1ebddf8, 0x991be14c, 0xdb6e6b0d,
        0xc67b5510, 0x6d672c37, 0x2765d43b, 0xdcd0e804, 0xf1290dc7, 0xcc00ffa3, 0xb5390f92, 0x690fed0b,
        0x667b9ffb, 0xcedb7d9c, 0xa091cf0b, 0xd9155ea3, 0xbb132f88, 0x515bad24, 0x7b9479bf, 0x763bd6eb,
        0x37392eb3, 0xcc115979, 0x8026e297, 0xf42e312d, 0x6842ada7, 0xc66a2b3b, 0x12754ccc, 0x782ef11c,
        0x6a124237, 0xb79251e7, 0x06a1bbe6, 0x4bfb6350, 0x1a6b1018, 0x11caedfa, 0x3d25bdd8, 0xe2e1c3c9,
        0x44421659, 0x0a121386, 0xd90cec6e, 0xd5abea2a, 0x64af674e, 0xda86a85f, 0xbebfe988, 0x64e4c3fe,
        0x9dbc8057, 0xf0f7c086, 0x60787bf8, 0x6003604d, 0xd1fd8346, 0xf6381fb0, 0x7745ae04, 0xd736fccc,
        0x83426b33, 0xf01eab71, 0xb0804187, 0x3c005e5f, 0x77a057be, 0xbde8ae24, 0x55464299, 0xbf582e61,
        0x4e58f48f, 0xf2ddfda2, 0xf474ef38, 0x8789bdc2, 0x5366f9c3, 0xc8b38e74, 0xb475f255, 0x46fcd9b9,
        0x7aeb2661, 0x8b1ddf84, 0x846a0e79, 0x915f95e2, 0x466e598e, 0x20b45770, 0x8cd55591, 0xc902de4c,
        0xb90bace1, 0xbb8205d0, 0x11a86248, 0x7574a99e, 0xb77f19b6, 0xe0a9dc09, 0x662d09a1, 0xc4324633,
        0xe85a1f02, 0x09f0be8c, 0x4a99a025, 0x1d6efe10, 0x1ab93d1d, 0x0ba5a4df, 0xa186f20f, 0x2868f169,
        0xdcb7da83, 0x573906fe, 0xa1e2ce9b, 0x4fcd7f52, 0x50115e01, 0xa70683fa, 0xa002b5c4, 0x0de6d027,
        0x9af88c27, 0x773f8641, 0xc3604c06, 0x61a806b5, 0xf0177a28, 0xc0f586e0, 0x006058aa, 0x30dc7d62,
        0x11e69ed7, 0x2338ea63, 0x53c2dd94, 0xc2c21634, 0xbbcbee56, 0x90bcb6de, 0xebfc7da1, 0xce591d76,
        0x6f05e409, 0x4b7c0188, 0x39720a3d, 0x7c927c24, 0x86e3725f, 0x724d9db9, 0x1ac15bb4, 0xd39eb8fc,
        0xed545578, 0x08fca5b5, 0xd83d7cd3, 0x4dad0fc4, 0x1e50ef5e, 0xb161e6f8, 0xa28514d9, 0x6c51133c,
        0x6fd5c7e7, 0x56e14ec4, 0x362abfce, 0xddc6c837, 0xd79a3234, 0x92638212, 0x670efa8e, 0x406000e0,
    ],
    [
        0x3a39ce37, 0xd3faf5cf, 0xabc27737, 0x5ac52d1b, 0x5cb0679e, 0x4fa33742, 0xd3822740, 0x99bc9bbe,
        0xd5118e9d, 0xbf0f7315, 0xd62d1c7e, 0xc700c47b, 0xb78c1b6b, 0x21a19045, 0xb26eb1be, 0x6a366eb4,
        0x5748ab2f, 0xbc946e79, 0xc6a376d2, 0x6549c2c8, 0x530ff8ee, 0x468dde7d, 0xd5730a1d, 0x4cd04dc6,
        0x2939bbdb, 0xa9ba4650, 0xac9526e8, 0xbe5ee304, 0xa1fad5f0, 0x6a2d519a, 0x63ef8ce2, 0x9a86ee22,
        0xc089c2b8, 0x43242ef6, 0xa51e03aa, 0x9cf2d0a4, 0x83c061ba, 0x9be96a4d, 0x8fe51550, 0xba645bd6,
        0x2826a2f9, 0xa73a3ae1, 0x4ba99586, 0xef5562e9, 0xc72fefd3, 0xf752f7da, 0x3f046f69, 0x77fa0a59,
        0x80e4a915, 0x87b08601, 0x9b09e6ad, 0x3b3ee593, 0xe990fd5a, 0x9e34d797, 0x2cf0b7d9, 0x022b8b51,
        0x96d5ac3a, 0x017da67d, 0xd1cf3ed6, 0x7c7d2d28, 0x1f9f25cf, 0xadf2b89b, 0x5ad6b472, 0x5a88f54c,
        0xe029ac71, 0xe019a5e6, 0x47b0acfd, 0xed93fa9b, 0xe8d3c48d, 0x283b57cc, 0xf8d56629, 0x79132e28,
        0x785f0191, 0xed756055, 0xf7960e44, 0xe3d35e8c, 0x15056dd4, 0x88f46dba, 0x03a16125, 0x0564f0bd,
        0xc3eb9e15, 0x3c9057a2, 0x97271aec, 0xa93a072a, 0x1b3f6d9b, 0x1e6321f5, 0xf59c66fb, 0x26dcf319,
        0x7533d928, 0xb155fdf5, 0x03563482, 0x8aba3cbb, 0x28517711, 0xc20ad9f8, 0xabcc5167, 0xccad925f,
        0x4de81751, 0x3830dc8e, 0x379d5862, 0x9320f991, 0xea7a90c2, 0xfb3e7bce, 0x5121ce64, 0x774fbe32,
        0xa8b6e37e, 0xc3293d46, 0x48de5369, 0x6413e680, 0xa2ae0810, 0xdd6db224, 0x69852dfd, 0x09072166,
        0xb39a460a, 0x6445c0dd, 0x586cdecf, 0x1c20c8ae, 0x5bbef7dd, 0x1b588d40, 0xccd2017f, 0x6bb4e3bb,
        0xdda26a7e, 0x3a59ff45, 0x3e350a44, 0xbcb4cdd5, 0x72eacea8, 0xfa6484bb, 0x8d6612ae, 0xbf3c6f47,
        0xd29be463, 0x542f5d9e, 0xaec2771b, 0xf64e6370, 0x740e0d8d, 0xe75b1357, 0xf8721671, 0xaf537d5d,
        0x4040cb08, 0x4eb4e2cc, 0x34d2466a, 0x0115af84, 0xe1b00428, 0x95983a1d, 0x06b89fb4, 0xce6ea048,
        0x6f3f3b82, 0x3520ab82, 0x011a1d4b, 0x277227f8, 0x611560b1, 0xe7933fdc, 0xbb3a792b, 0x344525bd,
        0xa08839e1, 0x51ce794b, 0x2f32c9b7, 0xa01fbac9, 0xe01cc87e, 0xbcc7d1f6, 0xcf0111c3, 0xa1e8aac7,
        0x1a908749, 0xd44fbd9a, 0xd0dadecb, 0xd50ada38, 0x0339c32a, 0xc6913667, 0x8df9317c, 0xe0b12b4f,
        0xf79e59b7, 0x43f5bb3a, 0xf2d519ff, 0x27d9459c, 0xbf97222c, 0x15e6fc2a, 0x0f91fc71, 0x9b941525,
        0xfae59361, 0xceb69ceb, 0xc2a86459, 0x12baa8d1, 0xb6c1075e, 0xe3056a0c, 0x10d25065, 0xcb03a442,
        0xe0ec6e0e, 0x1698db3b, 0x4c98a0be, 0x3278e964, 0x9f1f9532, 0xe0d392df, 0xd3a0342b, 0x8971f21e,
        0x1b0a7441, 0x4ba3348c, 0xc5be7120, 0xc37632d8, 0xdf359f8d, 0x9b992f2e, 0xe60b6f47, 0x0fe3f11d,
        0xe54cda54, 0x1edad891, 0xce6279cf, 0xcd3e7e6f, 0x1618b166, 0xfd2c1d05, 0x848fd2c5, 0xf6fb2299,
        0xf523f357, 0xa6327623, 0x93a83531, 0x56cccd02, 0xacf08162, 0x5a75ebb5, 0x6e163697, 0x88d273cc,
        0xde966292, 0x81b949d0, 0x4c50901b, 0x71c65614, 0xe6c6c7bd, 0x327a140a, 0x45e1d006, 0xc3f27b9a,
        0xc9aa53fd, 0x62a80f00, 0xbb25bfe2, 0x35bdd2f6, 0x71126905, 0xb2040222, 0xb6cbcf7c, 0xcd769c2b,
        0x53113ec0, 0x1640e3d3, 0x38abbd60, 0x2547adf0, 0xba38209c, 0xf746ce76, 0x77afa1c5, 0x20756060,
        0x85cbfe4e, 0x8ae88dd8, 0x7aaaf9b0, 0x4cf9aa7e, 0x1948c25c, 0x02fb8a8c, 0x01c36ae4, 0xd6ebe1f9,
        0x90d4f869, 0xa65cdea0, 0x3f09252d, 0xc208e69f, 0xb74e6132, 0xce77e25b, 0x578fdfe3, 0x3ac372e6,
    ],
];

/// Self-contained FIPS 180-4 SHA-1 used exclusively for Navicat 11 legacy key derivation (`SHA1("3DC5CA39")`).
fn sha1_digest(data: &[u8]) -> [u8; 20] {
    let mut h0: u32 = 0x67452301;
    let mut h1: u32 = 0xefcdab89;
    let mut h2: u32 = 0x98badcfe;
    let mut h3: u32 = 0x10325476;
    let mut h4: u32 = 0xc3d2e1f0;

    let bit_len = (data.len() as u64).wrapping_mul(8);
    let mut padded = Vec::with_capacity((data.len() + 9).div_ceil(64) * 64);
    padded.extend_from_slice(data);
    padded.push(0x80);
    while (padded.len() % 64) != 56 {
        padded.push(0x00);
    }
    padded.extend_from_slice(&bit_len.to_be_bytes());

    for block_offset in (0..padded.len()).step_by(64) {
        let chunk = &padded[block_offset..block_offset + 64];
        let mut w = [0u32; 80];
        for (i, slot) in w.iter_mut().take(16).enumerate() {
            let base = i * 4;
            *slot = u32::from_be_bytes([
                chunk[base],
                chunk[base + 1],
                chunk[base + 2],
                chunk[base + 3],
            ]);
        }
        for i in 16..80 {
            w[i] = (w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16]).rotate_left(1);
        }

        let mut a = h0;
        let mut b = h1;
        let mut c = h2;
        let mut d = h3;
        let mut e = h4;

        for (i, &wi) in w.iter().enumerate() {
            let (f, k) = match i {
                0..=19 => ((b & c) | ((!b) & d), 0x5a827999u32),
                20..=39 => (b ^ c ^ d, 0x6ed9eba1u32),
                40..=59 => ((b & c) | (b & d) | (c & d), 0x8f1bbcdcu32),
                _ => (b ^ c ^ d, 0xca62c1d6u32),
            };
            let temp = a
                .rotate_left(5)
                .wrapping_add(f)
                .wrapping_add(e)
                .wrapping_add(k)
                .wrapping_add(wi);
            e = d;
            d = c;
            c = b.rotate_left(30);
            b = a;
            a = temp;
        }

        h0 = h0.wrapping_add(a);
        h1 = h1.wrapping_add(b);
        h2 = h2.wrapping_add(c);
        h3 = h3.wrapping_add(d);
        h4 = h4.wrapping_add(e);
    }

    let mut out = [0u8; 20];
    out[0..4].copy_from_slice(&h0.to_be_bytes());
    out[4..8].copy_from_slice(&h1.to_be_bytes());
    out[8..12].copy_from_slice(&h2.to_be_bytes());
    out[12..16].copy_from_slice(&h3.to_be_bytes());
    out[16..20].copy_from_slice(&h4.to_be_bytes());
    out
}

/// Self-contained zeroizing pure-Rust Blowfish block cipher (big-endian 64-bit block).
struct BlowfishCipher {
    p: [u32; 18],
    s: Box<[[u32; 256]; 4]>,
}

impl Drop for BlowfishCipher {
    fn drop(&mut self) {
        self.p.zeroize();
        for sbox in self.s.iter_mut() {
            sbox.zeroize();
        }
    }
}

impl BlowfishCipher {
    fn new(key: &[u8]) -> CoreResult<Self> {
        if key.is_empty() || key.len() > 56 {
            return Err(CoreError::InvalidConfig(
                "Blowfish 密钥长度必须在 1~56 字节之间".to_string(),
            ));
        }
        let mut cipher = Self {
            p: BLOWFISH_ORIG_P,
            s: Box::new(BLOWFISH_ORIG_S),
        };

        let mut j = 0usize;
        for pi in &mut cipher.p {
            let mut data = 0u32;
            for _ in 0..4 {
                data = (data << 8) | u32::from(key[j]);
                j = (j + 1) % key.len();
            }
            *pi ^= data;
        }

        let mut l = 0u32;
        let mut r = 0u32;
        for i in (0..18).step_by(2) {
            (l, r) = cipher.encipher_words(l, r);
            cipher.p[i] = l;
            cipher.p[i + 1] = r;
        }
        for sb in 0..4 {
            for i in (0..256).step_by(2) {
                (l, r) = cipher.encipher_words(l, r);
                cipher.s[sb][i] = l;
                cipher.s[sb][i + 1] = r;
            }
        }
        Ok(cipher)
    }

    #[inline]
    fn feistel(&self, x: u32) -> u32 {
        let a = ((x >> 24) & 0xff) as usize;
        let b = ((x >> 16) & 0xff) as usize;
        let c = ((x >> 8) & 0xff) as usize;
        let d = (x & 0xff) as usize;
        self.s[0][a]
            .wrapping_add(self.s[1][b])
            .bitxor_u32(self.s[2][c])
            .wrapping_add(self.s[3][d])
    }

    #[inline]
    fn encipher_words(&self, mut l: u32, mut r: u32) -> (u32, u32) {
        for i in 0..16 {
            l ^= self.p[i];
            r ^= self.feistel(l);
            std::mem::swap(&mut l, &mut r);
        }
        std::mem::swap(&mut l, &mut r);
        r ^= self.p[16];
        l ^= self.p[17];
        (l, r)
    }

    #[inline]
    fn decipher_words(&self, mut l: u32, mut r: u32) -> (u32, u32) {
        for i in (2..18).rev() {
            l ^= self.p[i];
            r ^= self.feistel(l);
            std::mem::swap(&mut l, &mut r);
        }
        std::mem::swap(&mut l, &mut r);
        r ^= self.p[1];
        l ^= self.p[0];
        (l, r)
    }

    fn encrypt_block(&self, block: [u8; 8]) -> [u8; 8] {
        let l = u32::from_be_bytes([block[0], block[1], block[2], block[3]]);
        let r = u32::from_be_bytes([block[4], block[5], block[6], block[7]]);
        let (el, er) = self.encipher_words(l, r);
        let mut out = [0u8; 8];
        out[0..4].copy_from_slice(&el.to_be_bytes());
        out[4..8].copy_from_slice(&er.to_be_bytes());
        out
    }

    fn decrypt_block(&self, block: [u8; 8]) -> [u8; 8] {
        let l = u32::from_be_bytes([block[0], block[1], block[2], block[3]]);
        let r = u32::from_be_bytes([block[4], block[5], block[6], block[7]]);
        let (dl, dr) = self.decipher_words(l, r);
        let mut out = [0u8; 8];
        out[0..4].copy_from_slice(&dl.to_be_bytes());
        out[4..8].copy_from_slice(&dr.to_be_bytes());
        out
    }
}

trait BitXorExt {
    fn bitxor_u32(self, rhs: u32) -> u32;
}

impl BitXorExt for u32 {
    #[inline]
    fn bitxor_u32(self, rhs: u32) -> u32 {
        self ^ rhs
    }
}

fn xor_block8(a: [u8; 8], b: [u8; 8]) -> [u8; 8] {
    let mut out = [0u8; 8];
    for i in 0..8 {
        out[i] = a[i] ^ b[i];
    }
    out
}

fn decode_hex_bytes(hex_str: &str) -> CoreResult<Vec<u8>> {
    let trimmed = hex_str.trim();
    if trimmed.is_empty() {
        return Ok(Vec::new());
    }
    if !trimmed.len().is_multiple_of(2) {
        return Err(CoreError::ParseError(
            "十六进制密文长度必须为偶数".to_string(),
        ));
    }
    let mut out = Vec::with_capacity(trimmed.len() / 2);
    let bytes = trimmed.as_bytes();
    for i in (0..bytes.len()).step_by(2) {
        let pair = std::str::from_utf8(&bytes[i..i + 2])
            .map_err(|_| CoreError::ParseError("非法的十六进制字符".to_string()))?;
        let val = u8::from_str_radix(pair, 16)
            .map_err(|_| CoreError::ParseError("非法的十六进制字节".to_string()))?;
        out.push(val);
    }
    Ok(out)
}

fn encode_hex_upper(bytes: &[u8]) -> String {
    use std::fmt::Write as _;
    let mut out = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        let _ = write!(out, "{b:02X}");
    }
    out
}

/// Encrypts a plaintext password using Navicat 11 format (`SHA-1("3DC5CA39")` + Blowfish XOR-CBC chain).
pub fn encrypt_navicat_v11_password(plain: &str) -> String {
    if plain.is_empty() {
        return String::new();
    }
    let mut key = sha1_digest(NAVICAT_V11_PASSPHRASE);
    let cipher = BlowfishCipher::new(&key).expect("20-byte SHA-1 key is valid Blowfish key");
    key.zeroize();

    let mut cv = cipher.encrypt_block([0xFF; 8]);
    let pt = plain.as_bytes();
    let full_blocks = pt.len() / 8;
    let rem = pt.len() % 8;
    let mut out = Vec::with_capacity(pt.len());

    for i in 0..full_blocks {
        let mut blk = [0u8; 8];
        blk.copy_from_slice(&pt[i * 8..(i + 1) * 8]);
        let xored = xor_block8(blk, cv);
        let enc = cipher.encrypt_block(xored);
        cv = xor_block8(cv, enc);
        out.extend_from_slice(&enc);
    }
    if rem > 0 {
        let cv_enc = cipher.encrypt_block(cv);
        let start = full_blocks * 8;
        for j in 0..rem {
            out.push(pt[start + j] ^ cv_enc[j]);
        }
    }
    cv.zeroize();
    encode_hex_upper(&out)
}

/// Decrypts a Navicat 11 hex password into a `Zeroizing<String>`.
pub fn decrypt_navicat_v11_password(hex_cipher: &str) -> CoreResult<Zeroizing<String>> {
    let ct = decode_hex_bytes(hex_cipher)?;
    if ct.is_empty() {
        return Ok(Zeroizing::new(String::new()));
    }
    let mut key = sha1_digest(NAVICAT_V11_PASSPHRASE);
    let cipher = BlowfishCipher::new(&key)?;
    key.zeroize();

    let mut cv = cipher.encrypt_block([0xFF; 8]);
    let full_blocks = ct.len() / 8;
    let rem = ct.len() % 8;
    let mut plain_bytes = Zeroizing::new(Vec::with_capacity(ct.len()));

    for i in 0..full_blocks {
        let mut enc = [0u8; 8];
        enc.copy_from_slice(&ct[i * 8..(i + 1) * 8]);
        let mut dec = cipher.decrypt_block(enc);
        let mut blk = xor_block8(dec, cv);
        dec.zeroize();
        cv = xor_block8(cv, enc);
        plain_bytes.extend_from_slice(&blk);
        blk.zeroize();
    }
    if rem > 0 {
        let mut cv_enc = cipher.encrypt_block(cv);
        let start = full_blocks * 8;
        for j in 0..rem {
            plain_bytes.push(ct[start + j] ^ cv_enc[j]);
        }
        cv_enc.zeroize();
    }
    cv.zeroize();

    let s = std::str::from_utf8(&plain_bytes)
        .map_err(|_| CoreError::ParseError("Navicat 11 密码解密结果不是有效 UTF-8".to_string()))?
        .to_string();
    Ok(Zeroizing::new(s))
}

/// Encrypts a plaintext password using Navicat 12+ format (`AES-128-CBC` with `libcckeylibcckey` / `libcciv libcciv `).
pub fn encrypt_navicat_v12_password(plain: &str) -> String {
    if plain.is_empty() {
        return String::new();
    }
    let pt = plain.as_bytes();
    let padded_cap = (pt.len() / 16 + 1) * 16;
    let mut buf = Zeroizing::new(vec![0u8; padded_cap]);
    buf[..pt.len()].copy_from_slice(pt);
    let ct = Aes128CbcEnc::new(NAVICAT_V12_AES_KEY.into(), NAVICAT_V12_AES_IV.into())
        .encrypt_padded_mut::<Pkcs7>(&mut buf, pt.len())
        .expect("buffer has exact PKCS7 block capacity");
    encode_hex_upper(ct)
}

/// Decrypts a Navicat 12+ hex password into a `Zeroizing<String>`.
pub fn decrypt_navicat_v12_password(hex_cipher: &str) -> CoreResult<Zeroizing<String>> {
    let ct = decode_hex_bytes(hex_cipher)?;
    if ct.is_empty() {
        return Ok(Zeroizing::new(String::new()));
    }
    if !ct.len().is_multiple_of(16) {
        return Err(CoreError::ParseError(
            "Navicat 12+ AES-128-CBC 密文字节数必须为 16 的倍数".to_string(),
        ));
    }
    let mut buf = Zeroizing::new(ct);
    let pt = Aes128CbcDec::new(NAVICAT_V12_AES_KEY.into(), NAVICAT_V12_AES_IV.into())
        .decrypt_padded_mut::<Pkcs7>(&mut buf)
        .map_err(|_| CoreError::ParseError("Navicat 12+ PKCS7 解密校验失败".to_string()))?;
    let s = std::str::from_utf8(pt)
        .map_err(|_| CoreError::ParseError("Navicat 12+ 密码解密结果不是有效 UTF-8".to_string()))?
        .to_string();
    Ok(Zeroizing::new(s))
}

fn is_plausible_password_text(s: &str) -> bool {
    !s.chars()
        .any(|c| c.is_control() && !matches!(c, '\t' | '\n' | '\r'))
}

/// Auto-detects Navicat 12+ (`AES-128-CBC`) vs Navicat 11 (`Blowfish`) from `.ncx` `Ver` attribute and ciphertext geometry.
pub fn decrypt_navicat_password_auto(
    hex_cipher: &str,
    ncx_ver: Option<&str>,
) -> CoreResult<Zeroizing<String>> {
    let trimmed = hex_cipher.trim();
    if trimmed.is_empty() {
        return Ok(Zeroizing::new(String::new()));
    }
    let prefer_v11 = ncx_ver
        .map(str::trim)
        .is_some_and(|v| v == "1.0" || v.starts_with("11"));

    // Only multiples of 32 hex chars (16 bytes) can be AES-128-CBC
    if !prefer_v11 && trimmed.len() >= 32 && trimmed.len().is_multiple_of(32) {
        if let Ok(v12) = decrypt_navicat_v12_password(trimmed) {
            if is_plausible_password_text(v12.as_str()) {
                return Ok(v12);
            }
        }
    }
    match decrypt_navicat_v11_password(trimmed) {
        Ok(v11) if is_plausible_password_text(v11.as_str()) => Ok(v11),
        Ok(v11) => {
            if let Ok(v12) = decrypt_navicat_v12_password(trimmed) {
                if is_plausible_password_text(v12.as_str()) {
                    return Ok(v12);
                }
            }
            Ok(v11)
        }
        Err(err) => {
            if prefer_v11 && trimmed.len() >= 32 && trimmed.len().is_multiple_of(32) {
                if let Ok(v12) = decrypt_navicat_v12_password(trimmed) {
                    return Ok(v12);
                }
            }
            Err(err)
        }
    }
}

// ============================================================================
// Profile Builder & URL / Percent Decoding Helpers
// ============================================================================

fn percent_decode_str(input: &str) -> Zeroizing<String> {
    let bytes = input.as_bytes();
    let mut out = Zeroizing::new(Vec::with_capacity(bytes.len()));
    let mut i = 0usize;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            if let Ok(hex_pair) = std::str::from_utf8(&bytes[i + 1..i + 3]) {
                if let Ok(val) = u8::from_str_radix(hex_pair, 16) {
                    out.push(val);
                    i += 3;
                    continue;
                }
            }
        }
        out.push(bytes[i]);
        i += 1;
    }
    Zeroizing::new(String::from_utf8_lossy(&out).into_owned())
}

#[allow(clippy::too_many_arguments)]
fn build_competitor_profile(
    source_type: CompetitorSourceType,
    name: String,
    source_uuid: Option<String>,
    db_type: DbEngineType,
    host: Option<String>,
    port: Option<u16>,
    database: Option<String>,
    username: Option<String>,
    raw_url_override: Option<&str>,
    mut driver_properties: BTreeMap<String, String>,
    ssh: Option<SshTunnelConfig>,
    ssl: Option<SslConfig>,
    read_only: bool,
    env: EnvLevel,
    color: Option<String>,
    has_password: bool,
) -> ConnectionProfile {
    strip_sensitive_driver_properties(&mut driver_properties);
    let clean_host = host
        .map(|h| h.trim().to_string())
        .filter(|h| !h.is_empty());
    let eff_port = port.filter(|&p| p > 0).or_else(|| db_type.default_port());
    let clean_db = database
        .map(|d| d.trim().to_string())
        .filter(|d| !d.is_empty());
    let clean_user = username
        .map(|u| u.trim().to_string())
        .filter(|u| !u.is_empty());

    let jdbc_url = match raw_url_override.map(str::trim).filter(|u| !u.is_empty()) {
        Some(raw_u) => sanitize_connection_url(raw_u),
        None => build_jdbc_url(
            &db_type,
            clean_host.as_deref(),
            eff_port,
            clean_db.as_deref(),
            &driver_properties,
            None,
        ),
    };

    let display_name = if name.trim().is_empty() {
        let h = clean_host.as_deref().unwrap_or("local");
        let d = clean_db.as_deref().unwrap_or(db_type.as_pacer_db_type());
        format!("{}-{h}-{d}", db_type.as_pacer_db_type())
    } else {
        name.trim().to_string()
    };

    let direct = DirectConfig {
        db_type: db_type.clone(),
        host: clean_host.clone(),
        port: eff_port,
        database: clean_db.clone(),
        jdbc_url,
        driver_ref: Some(db_type.as_pacer_db_type().to_string()),
        driver_class: None,
        username: clean_user,
        driver_properties,
        ssh,
        ssl,
        read_only,
        schema_pattern: None,
        object_filter: None,
        options: None,
        connection_type: Some("default".to_string()),
        auth_type: Some("userPassword".to_string()),
        password_save_mode: Some(if has_password { "forever" } else { "never" }.to_string()),
        socket_path: None,
        has_saved_password: has_password,
        driver_override_mode: None,
        external_driver_jar: None,
        external_driver_class: None,
        odbc_driver_name: None,
        odbc_connection_string: None,
        ssh_jump_hosts: Vec::new(),
        use_ssh_agent: false,
        proxy_url: None,
        cloud_auth_type: None,
        keepalive_secs: None,
        color_tag: color.clone(),
    };

    ConnectionProfile {
        id: Uuid::new_v4().to_string(),
        name: display_name,
        project_id: None,
        source_uuid,
        db_type: db_type.clone(),
        env,
        color,
        comment: Some(format!("Imported from {}", source_type.as_str())),
        tags: vec![source_type.as_str().to_string()],
        resource_groups: Vec::new(),
        capabilities: CapabilityFlags::direct_full(read_only),
        mode: ConnectionMode::Direct(direct),
        fingerprint: ConnectionFingerprint {
            db_type,
            host: clean_host,
            port: eff_port,
            database: clean_db,
        },
    }
}

fn xml_attr_map(e: &BytesStart<'_>) -> HashMap<String, String> {
    let mut map = HashMap::new();
    for attr in e.attributes().flatten() {
        let key = String::from_utf8_lossy(attr.key.as_ref()).to_string();
        let val = attr
            .unescape_value()
            .map(|c| c.into_owned())
            .unwrap_or_else(|_| String::from_utf8_lossy(&attr.value).into_owned());
        map.insert(key, val);
    }
    map
}

fn get_attr_ci<'a>(attrs: &'a HashMap<String, String>, key: &str) -> Option<&'a str> {
    attrs
        .get(key)
        .map(String::as_str)
        .or_else(|| {
            attrs
                .iter()
                .find(|(k, _)| k.eq_ignore_ascii_case(key))
                .map(|(_, v)| v.as_str())
        })
}

// ============================================================================
// 1. Navicat `.ncx` XML Importer
// ============================================================================

fn map_navicat_conn_type(raw: &str) -> DbEngineType {
    match raw.trim().to_ascii_uppercase().as_str() {
        "MYSQL" => DbEngineType::MySql,
        "MARIADB" => DbEngineType::MariaDb,
        "PGSQL" | "POSTGRESQL" | "POSTGRES" => DbEngineType::PostgreSql,
        "ORA" | "ORACLE" => DbEngineType::Oracle,
        "MSSQL" | "SQLSERVER" => DbEngineType::SqlServer,
        "SQLITE" => DbEngineType::Sqlite,
        "MONGODB" | "MONGO" => DbEngineType::MongoDb,
        "REDIS" => DbEngineType::Redis,
        other => DbEngineType::from_str_loose(other),
    }
}

pub fn parse_navicat_ncx(xml: &str, default_env: Option<EnvLevel>) -> CoreResult<CompetitorParseBatch> {
    let mut reader = Reader::from_str(xml);
    reader.config_mut().trim_text(true);

    let mut ncx_ver: Option<String> = None;
    let mut batch = CompetitorParseBatch::default();
    let env = default_env.unwrap_or(EnvLevel::Unknown);

    loop {
        match reader.read_event() {
            Ok(Event::Start(ref e)) | Ok(Event::Empty(ref e)) => {
                let tag = String::from_utf8_lossy(e.name().as_ref()).to_string();
                let attrs = xml_attr_map(e);
                if tag.eq_ignore_ascii_case("Connections") {
                    if let Some(v) = get_attr_ci(&attrs, "Ver") {
                        ncx_ver = Some(v.to_string());
                    }
                } else if tag.eq_ignore_ascii_case("Connection") {
                    let name = get_attr_ci(&attrs, "ConnectionName")
                        .unwrap_or("")
                        .to_string();
                    let conn_type_raw = get_attr_ci(&attrs, "ConnType").unwrap_or("MYSQL");
                    let db_type = map_navicat_conn_type(conn_type_raw);
                    let host = get_attr_ci(&attrs, "Host").map(ToString::to_string);
                    let port = get_attr_ci(&attrs, "Port").and_then(|p| p.trim().parse::<u16>().ok());
                    let database = get_attr_ci(&attrs, "DatabaseFileName")
                        .filter(|s| !s.trim().is_empty())
                        .or_else(|| {
                            get_attr_ci(&attrs, "InitialDatabase").filter(|s| !s.trim().is_empty())
                        })
                        .or_else(|| {
                            get_attr_ci(&attrs, "Database").filter(|s| !s.trim().is_empty())
                        })
                        .map(ToString::to_string);
                    let username = get_attr_ci(&attrs, "UserName").map(ToString::to_string);

                    let mut item_warnings = Vec::new();
                    let password = match get_attr_ci(&attrs, "Password")
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                    {
                        Some(hex_ct) => match decrypt_navicat_password_auto(hex_ct, ncx_ver.as_deref()) {
                            Ok(z) if !z.is_empty() => Some(z),
                            Ok(_) => None,
                            Err(err) => {
                                item_warnings.push(format!("密码字段解密失败，已跳过密码导入: {err}"));
                                None
                            }
                        },
                        None => None,
                    };

                    let ssh_enabled = get_attr_ci(&attrs, "SSH")
                        .is_some_and(|v| v.eq_ignore_ascii_case("true") || v == "1");
                    let ssh = if ssh_enabled {
                        let ssh_host = get_attr_ci(&attrs, "SSH_Host").unwrap_or("").trim().to_string();
                        if ssh_host.is_empty() {
                            None
                        } else {
                            let ssh_port = get_attr_ci(&attrs, "SSH_Port")
                                .and_then(|p| p.trim().parse::<u16>().ok())
                                .unwrap_or(22);
                            let ssh_user = get_attr_ci(&attrs, "SSH_UserName")
                                .unwrap_or("")
                                .to_string();
                            let auth_raw = get_attr_ci(&attrs, "SSH_AuthenMethod").unwrap_or("Password");
                            let auth_type = if auth_raw.to_ascii_lowercase().contains("key") {
                                "privateKey".to_string()
                            } else {
                                "password".to_string()
                            };
                            if get_attr_ci(&attrs, "SSH_Password")
                                .is_some_and(|s| !s.trim().is_empty())
                            {
                                item_warnings.push(
                                    "检测到 SSH 隧道密码，出于安全原因需在连接设置中单独配置".to_string(),
                                );
                            }
                            Some(SshTunnelConfig {
                                id: None,
                                config_name: None,
                                host: ssh_host,
                                port: ssh_port,
                                username: ssh_user,
                                auth_type,
                                key_file: None,
                                local_port: None,
                                enabled: true,
                                password: None,
                                passphrase: None,
                                ssh_jump_hosts: Vec::new(),
                                use_ssh_agent: false,
                                proxy_url: None,
                                keepalive_secs: None,
                            })
                        }
                    } else {
                        None
                    };

                    let ssl_enabled = get_attr_ci(&attrs, "SSL")
                        .is_some_and(|v| v.eq_ignore_ascii_case("true") || v == "1");
                    let ssl = if ssl_enabled {
                        Some(SslConfig {
                            enabled: true,
                            ..Default::default()
                        })
                    } else {
                        None
                    };

                    let source_uuid = Some(format!(
                        "navicat:{}:{}:{}",
                        conn_type_raw.to_ascii_lowercase(),
                        name,
                        host.as_deref().unwrap_or("local")
                    ));
                    let profile = build_competitor_profile(
                        CompetitorSourceType::NavicatNcx,
                        name,
                        source_uuid,
                        db_type,
                        host,
                        port,
                        database,
                        username,
                        None,
                        BTreeMap::new(),
                        ssh,
                        ssl,
                        false,
                        env,
                        None,
                        password.is_some(),
                    );
                    batch.connections.push(ParsedCompetitorConnection {
                        profile,
                        password,
                        source_type: CompetitorSourceType::NavicatNcx,
                        warnings: item_warnings,
                    });
                }
            }
            Ok(Event::Eof) => break,
            Err(e) => {
                return Err(CoreError::ParseError(format!(
                    "解析 Navicat .ncx XML 失败: {e}"
                )))
            }
            _ => {}
        }
    }

    Ok(batch)
}

// ============================================================================
// 2. JetBrains DataGrip / IntelliJ `dataSources.xml` & `dataSources.local.xml`
// ============================================================================

#[derive(Debug, Clone, Default)]
struct RawDatagripEntry {
    uuid: Option<String>,
    name: Option<String>,
    driver_ref: Option<String>,
    jdbc_driver: Option<String>,
    jdbc_url: Option<String>,
    user_name: Option<String>,
    read_only: Option<bool>,
    color: Option<String>,
    schema_pattern: Option<String>,
    properties: BTreeMap<String, String>,
    extracted_password: Option<Zeroizing<String>>,
}

fn parse_datagrip_xml_entries(xml: &str) -> CoreResult<Vec<RawDatagripEntry>> {
    let mut reader = Reader::from_str(xml);
    reader.config_mut().trim_text(true);

    let mut entries = Vec::new();
    let mut current: Option<RawDatagripEntry> = None;
    let mut active_child_tag: Option<String> = None;

    loop {
        match reader.read_event() {
            Ok(Event::Start(ref e)) => {
                let tag = String::from_utf8_lossy(e.name().as_ref()).to_string();
                let attrs = xml_attr_map(e);
                if tag == "data-source" {
                    current = Some(RawDatagripEntry {
                        uuid: get_attr_ci(&attrs, "uuid").map(ToString::to_string),
                        name: get_attr_ci(&attrs, "name").map(ToString::to_string),
                        ..Default::default()
                    });
                    active_child_tag = None;
                } else if let Some(ref mut cur) = current {
                    if tag == "property" {
                        if let (Some(k), Some(v)) =
                            (get_attr_ci(&attrs, "name"), get_attr_ci(&attrs, "value"))
                        {
                            if is_sensitive_property_key(k) {
                                if !v.trim().is_empty() && cur.extracted_password.is_none() {
                                    cur.extracted_password = Some(Zeroizing::new(v.to_string()));
                                }
                            } else {
                                cur.properties.insert(k.to_string(), v.to_string());
                            }
                        }
                    } else if tag == "color-mapping" || tag == "color" {
                        if let Some(c) = get_attr_ci(&attrs, "color").or_else(|| get_attr_ci(&attrs, "value")) {
                            cur.color = Some(c.to_string());
                        }
                        active_child_tag = Some(tag);
                    } else {
                        active_child_tag = Some(tag);
                    }
                }
            }
            Ok(Event::Empty(ref e)) => {
                let tag = String::from_utf8_lossy(e.name().as_ref()).to_string();
                let attrs = xml_attr_map(e);
                if tag == "data-source" {
                    entries.push(RawDatagripEntry {
                        uuid: get_attr_ci(&attrs, "uuid").map(ToString::to_string),
                        name: get_attr_ci(&attrs, "name").map(ToString::to_string),
                        ..Default::default()
                    });
                } else if let Some(ref mut cur) = current {
                    if tag == "property" {
                        if let (Some(k), Some(v)) =
                            (get_attr_ci(&attrs, "name"), get_attr_ci(&attrs, "value"))
                        {
                            if is_sensitive_property_key(k) {
                                if !v.trim().is_empty() && cur.extracted_password.is_none() {
                                    cur.extracted_password = Some(Zeroizing::new(v.to_string()));
                                }
                            } else {
                                cur.properties.insert(k.to_string(), v.to_string());
                            }
                        }
                    } else if tag == "read-only" {
                        if let Some(val) = get_attr_ci(&attrs, "value") {
                            cur.read_only = Some(val.eq_ignore_ascii_case("true") || val == "1");
                        }
                    } else if (tag == "color" || tag == "color-mapping") && cur.color.is_none() {
                        cur.color = get_attr_ci(&attrs, "color")
                            .or_else(|| get_attr_ci(&attrs, "value"))
                            .map(ToString::to_string);
                    }
                }
            }
            Ok(Event::Text(ref t)) => {
                if let (Some(ref mut cur), Some(ref child)) = (&mut current, &active_child_tag) {
                    let val = t
                        .unescape()
                        .map(|c| c.into_owned())
                        .unwrap_or_else(|_| String::from_utf8_lossy(t.as_ref()).into_owned());
                    let trimmed = val.trim();
                    if !trimmed.is_empty() {
                        match child.as_str() {
                            "driver-ref" => cur.driver_ref = Some(trimmed.to_string()),
                            "jdbc-driver" => cur.jdbc_driver = Some(trimmed.to_string()),
                            "jdbc-url" => cur.jdbc_url = Some(trimmed.to_string()),
                            "user-name" => cur.user_name = Some(trimmed.to_string()),
                            "read-only" => {
                                cur.read_only =
                                    Some(trimmed.eq_ignore_ascii_case("true") || trimmed == "1");
                            }
                            "color" => cur.color = Some(trimmed.to_string()),
                            "schema-pattern" => cur.schema_pattern = Some(trimmed.to_string()),
                            _ => {}
                        }
                    }
                }
            }
            Ok(Event::End(ref e)) => {
                let tag = String::from_utf8_lossy(e.name().as_ref()).to_string();
                if tag == "data-source" {
                    if let Some(done) = current.take() {
                        entries.push(done);
                    }
                    active_child_tag = None;
                } else if active_child_tag.as_deref() == Some(tag.as_str()) {
                    active_child_tag = None;
                }
            }
            Ok(Event::Eof) => break,
            Err(e) => {
                return Err(CoreError::ParseError(format!(
                    "解析 DataGrip dataSources XML 失败: {e}"
                )))
            }
            _ => {}
        }
    }

    Ok(entries)
}

pub fn parse_datagrip_xml(
    xml: &str,
    local_xml: Option<&str>,
    default_env: Option<EnvLevel>,
) -> CoreResult<CompetitorParseBatch> {
    let mut main_entries = parse_datagrip_xml_entries(xml)?;
    if let Some(local_raw) = local_xml.filter(|s| !s.trim().is_empty()) {
        if let Ok(local_entries) = parse_datagrip_xml_entries(local_raw) {
            for loc in local_entries {
                if let Some(target) = main_entries.iter_mut().find(|m| {
                    (m.uuid.is_some() && m.uuid == loc.uuid)
                        || (m.name.is_some() && m.name == loc.name)
                }) {
                    if target.user_name.is_none() {
                        target.user_name = loc.user_name;
                    }
                    if target.read_only.is_none() {
                        target.read_only = loc.read_only;
                    }
                    if target.color.is_none() {
                        target.color = loc.color;
                    }
                    if target.jdbc_url.is_none() {
                        target.jdbc_url = loc.jdbc_url;
                    }
                    if target.extracted_password.is_none() {
                        target.extracted_password = loc.extracted_password;
                    }
                } else if loc.jdbc_url.is_some() || loc.driver_ref.is_some() {
                    main_entries.push(loc);
                }
            }
        }
    }

    let mut batch = CompetitorParseBatch::default();
    for mut entry in main_entries {
        let raw_url = entry.jdbc_url.clone().unwrap_or_default();
        let parsed_url = if !raw_url.is_empty() {
            parse_connection_url(
                &raw_url,
                entry.driver_ref.as_deref(),
                entry.jdbc_driver.as_deref(),
            )
            .ok()
        } else {
            None
        };

        let db_type = parsed_url
            .as_ref()
            .map(|p| p.db_type.clone())
            .filter(|t| !matches!(t, DbEngineType::Unknown(_)))
            .or_else(|| entry.driver_ref.as_deref().map(DbEngineType::from_str_loose))
            .or_else(|| entry.jdbc_driver.as_deref().map(DbEngineType::from_str_loose))
            .unwrap_or_else(|| DbEngineType::Unknown("jdbc".to_string()));

        if raw_url.is_empty() && matches!(db_type, DbEngineType::Unknown(_)) {
            batch.skipped_count += 1;
            continue;
        }

        let host = parsed_url.as_ref().and_then(|p| p.host.clone());
        let port = parsed_url.as_ref().and_then(|p| p.port);
        let database = parsed_url.as_ref().and_then(|p| p.database.clone());
        let username = entry
            .user_name
            .take()
            .or_else(|| parsed_url.as_ref().and_then(|p| p.username.clone()))
            .or_else(|| entry.properties.remove("user"));

        let mut password = entry.extracted_password.take();
        if password.is_none() {
            if let Some(url_pwd) = parsed_url.as_ref().and_then(|p| p.password.as_deref()) {
                if !url_pwd.is_empty() {
                    password = Some(Zeroizing::new(url_pwd.to_string()));
                }
            }
        }

        let mut warnings = Vec::new();
        if password.is_none() {
            warnings.push(
                "DataGrip 默认将密码保存在系统钥匙串 (KeePass / OS Keychain) 中，导入后首次连接请输入密码"
                    .to_string(),
            );
        }

        let inferred_env = entry
            .color
            .as_deref()
            .map(EnvLevel::from_datagrip_color)
            .filter(|e| *e != EnvLevel::Unknown)
            .or(default_env)
            .unwrap_or(EnvLevel::Unknown);

        let mut profile = build_competitor_profile(
            CompetitorSourceType::DatagripXml,
            entry.name.unwrap_or_default(),
            entry.uuid.map(|u| format!("datagrip:{u}")),
            db_type,
            host,
            port,
            database,
            username,
            if raw_url.is_empty() { None } else { Some(&raw_url) },
            entry.properties,
            None,
            None,
            entry.read_only.unwrap_or(false),
            inferred_env,
            entry.color,
            password.is_some(),
        );
        if let ConnectionMode::Direct(ref mut d) = profile.mode {
            d.driver_class = entry.jdbc_driver;
            d.schema_pattern = entry.schema_pattern;
            if let Some(dr) = entry.driver_ref {
                d.driver_ref = Some(dr);
            }
        }

        batch.connections.push(ParsedCompetitorConnection {
            profile,
            password,
            source_type: CompetitorSourceType::DatagripXml,
            warnings,
        });
    }

    Ok(batch)
}

// ============================================================================
// 3. TablePlus JSON & Sequel Ace / Sequel Pro XML Plist Importer
// ============================================================================

fn json_str_any(obj: &serde_json::Map<String, Value>, keys: &[&str]) -> Option<String> {
    for &key in keys {
        if let Some(v) = obj.get(key).or_else(|| {
            obj.iter()
                .find(|(k, _)| k.eq_ignore_ascii_case(key))
                .map(|(_, val)| val)
        }) {
            match v {
                Value::String(s) if !s.trim().is_empty() => return Some(s.trim().to_string()),
                Value::Number(n) => return Some(n.to_string()),
                _ => {}
            }
        }
    }
    None
}

fn parse_sequel_ace_plist(xml: &str, default_env: Option<EnvLevel>) -> CoreResult<CompetitorParseBatch> {
    let mut reader = Reader::from_str(xml);
    reader.config_mut().trim_text(true);

    let mut dict_stack: Vec<BTreeMap<String, String>> = Vec::new();
    let mut current_key_stack: Vec<Option<String>> = Vec::new();
    let mut active_tag: Option<String> = None;
    let mut collected_dicts: Vec<BTreeMap<String, String>> = Vec::new();

    loop {
        match reader.read_event() {
            Ok(Event::Start(ref e)) => {
                let tag = String::from_utf8_lossy(e.name().as_ref()).to_string();
                if tag == "dict" {
                    dict_stack.push(BTreeMap::new());
                    current_key_stack.push(None);
                    active_tag = None;
                } else {
                    active_tag = Some(tag);
                }
            }
            Ok(Event::Empty(ref e)) => {
                let tag = String::from_utf8_lossy(e.name().as_ref()).to_string();
                if matches!(tag.as_str(), "true" | "false") {
                    if let (Some(dict), Some(key_slot)) =
                        (dict_stack.last_mut(), current_key_stack.last_mut())
                    {
                        if let Some(k) = key_slot.take() {
                            dict.insert(k, tag);
                        }
                    }
                }
            }
            Ok(Event::Text(ref t)) => {
                let val = t
                    .unescape()
                    .map(|c| c.into_owned())
                    .unwrap_or_else(|_| String::from_utf8_lossy(t.as_ref()).into_owned());
                match active_tag.as_deref() {
                    Some("key") => {
                        if let Some(slot) = current_key_stack.last_mut() {
                            *slot = Some(val.trim().to_string());
                        }
                    }
                    Some("string" | "integer" | "real") => {
                        if let (Some(dict), Some(key_slot)) =
                            (dict_stack.last_mut(), current_key_stack.last_mut())
                        {
                            if let Some(k) = key_slot.take() {
                                dict.insert(k, val.trim().to_string());
                            }
                        }
                    }
                    _ => {}
                }
            }
            Ok(Event::End(ref e)) => {
                let tag = String::from_utf8_lossy(e.name().as_ref()).to_string();
                if tag == "dict" {
                    let _ = current_key_stack.pop();
                    if let Some(done) = dict_stack.pop() {
                        if done.contains_key("host")
                            || done.contains_key("socket")
                            || (done.contains_key("name") && done.contains_key("user"))
                        {
                            collected_dicts.push(done);
                        }
                    }
                }
                active_tag = None;
            }
            Ok(Event::Eof) => break,
            Err(e) => {
                return Err(CoreError::ParseError(format!(
                    "解析 Sequel Ace Plist XML 失败: {e}"
                )))
            }
            _ => {}
        }
    }

    let mut batch = CompetitorParseBatch::default();
    let env = default_env.unwrap_or(EnvLevel::Unknown);
    for dict in collected_dicts {
        let name = dict.get("name").cloned().unwrap_or_default();
        let host = dict.get("host").cloned().filter(|s| !s.is_empty());
        let port = dict.get("port").and_then(|p| p.parse::<u16>().ok());
        let database = dict.get("database").cloned().filter(|s| !s.is_empty());
        let username = dict.get("user").cloned().filter(|s| !s.is_empty());
        let password = dict
            .get("password")
            .filter(|s| !s.is_empty())
            .map(|s| Zeroizing::new(s.clone()));
        let ssh = dict
            .get("sshHost")
            .filter(|s| !s.trim().is_empty())
            .map(|sh| SshTunnelConfig {
                id: None,
                config_name: None,
                host: sh.trim().to_string(),
                port: dict
                    .get("sshPort")
                    .and_then(|p| p.parse::<u16>().ok())
                    .unwrap_or(22),
                username: dict.get("sshUser").cloned().unwrap_or_default(),
                auth_type: "password".to_string(),
                key_file: None,
                local_port: None,
                enabled: true,
                password: None,
                passphrase: None,
                ssh_jump_hosts: Vec::new(),
                use_ssh_agent: false,
                proxy_url: None,
                keepalive_secs: None,
            });
        let source_uuid = dict
            .get("id")
            .map(|id| format!("sequelace:{id}"))
            .or_else(|| Some(format!("sequelace:{name}:{}", host.as_deref().unwrap_or("local"))));

        let profile = build_competitor_profile(
            CompetitorSourceType::TableplusJson,
            name,
            source_uuid,
            DbEngineType::MySql,
            host,
            port,
            database,
            username,
            None,
            BTreeMap::new(),
            ssh,
            None,
            false,
            env,
            None,
            password.is_some(),
        );
        batch.connections.push(ParsedCompetitorConnection {
            profile,
            password,
            source_type: CompetitorSourceType::TableplusJson,
            warnings: Vec::new(),
        });
    }
    Ok(batch)
}

pub fn parse_tableplus_or_sequel(
    content: &str,
    default_env: Option<EnvLevel>,
) -> CoreResult<CompetitorParseBatch> {
    let trimmed = content.trim();
    if trimmed.starts_with("<?xml")
        || trimmed.starts_with("<!DOCTYPE plist")
        || trimmed.starts_with("<plist")
    {
        return parse_sequel_ace_plist(trimmed, default_env);
    }

    let root: Value = serde_json::from_str(trimmed)
        .map_err(|e| CoreError::ParseError(format!("解析 TablePlus JSON 失败: {e}")))?;

    let mut objects: Vec<serde_json::Map<String, Value>> = Vec::new();
    match root {
        Value::Array(arr) => {
            for item in arr {
                if let Value::Object(m) = item {
                    objects.push(m);
                }
            }
        }
        Value::Object(mut map) => {
            if let Some(Value::Array(conns)) = map
                .remove("Connections")
                .or_else(|| map.remove("connections"))
                .or_else(|| map.remove("favorites"))
            {
                for item in conns {
                    if let Value::Object(m) = item {
                        objects.push(m);
                    }
                }
            } else if map.contains_key("Driver")
                || map.contains_key("driver")
                || map.contains_key("ServerAddress")
                || map.contains_key("DatabaseHost")
                || map.contains_key("ConnectionName")
            {
                objects.push(map);
            } else {
                for (k, v) in map {
                    if let Value::Object(mut m) = v {
                        m.entry("ID".to_string()).or_insert(Value::String(k));
                        objects.push(m);
                    }
                }
            }
        }
        _ => {
            return Err(CoreError::ParseError(
                "TablePlus 配置必须是 JSON 对象或数组".to_string(),
            ))
        }
    }

    let mut batch = CompetitorParseBatch::default();
    for obj in objects {
        let driver_raw = json_str_any(&obj, &["Driver", "driver", "dbType", "engine"])
            .unwrap_or_else(|| "mysql".to_string());
        let db_type = DbEngineType::from_str_loose(&driver_raw);
        let name = json_str_any(&obj, &["ConnectionName", "name", "title"]).unwrap_or_default();
        let host = json_str_any(&obj, &["ServerAddress", "DatabaseHost", "host"]);
        let port = json_str_any(&obj, &["ServerPort", "DatabasePort", "port"])
            .and_then(|p| p.parse::<u16>().ok());
        let database = json_str_any(
            &obj,
            &["DatabaseName", "DatabasePath", "database", "dbName"],
        );
        let username = json_str_any(&obj, &["DatabaseUser", "username", "user"]);
        let password = json_str_any(&obj, &["DatabasePassword", "password"])
            .filter(|s| !s.is_empty())
            .map(Zeroizing::new);
        let raw_url = json_str_any(&obj, &["ConnectionURL", "DatabaseUrl", "url"]);

        let env = json_str_any(&obj, &["Enviroment", "Environment", "env"])
            .map(|e| EnvLevel::from_str_loose(&e))
            .filter(|e| *e != EnvLevel::Unknown)
            .or(default_env)
            .unwrap_or(EnvLevel::Unknown);
        let color = json_str_any(&obj, &["statusColor", "color"]);
        let id_hint = json_str_any(&obj, &["ID", "id"]).map(|u| format!("tableplus:{u}"));

        let is_over_ssh = obj
            .get("isOverSSH")
            .is_some_and(|v| v == &Value::Bool(true) || v.as_i64() == Some(1));
        let ssh = if is_over_ssh {
            json_str_any(&obj, &["ServerSSHAddress", "tSSHHost", "sshHost"]).map(|sh| {
                SshTunnelConfig {
                    id: None,
                    config_name: None,
                    host: sh,
                    port: json_str_any(&obj, &["ServerSSHPort", "tSSHPort", "sshPort"])
                        .and_then(|p| p.parse::<u16>().ok())
                        .unwrap_or(22),
                    username: json_str_any(&obj, &["ServerSSHUser", "tSSHUser", "sshUser"])
                        .unwrap_or_default(),
                    auth_type: "password".to_string(),
                    key_file: None,
                    local_port: None,
                    enabled: true,
                    password: None,
                    passphrase: None,
                    ssh_jump_hosts: Vec::new(),
                    use_ssh_agent: false,
                    proxy_url: None,
                    keepalive_secs: None,
                }
            })
        } else {
            None
        };

        let profile = build_competitor_profile(
            CompetitorSourceType::TableplusJson,
            name,
            id_hint,
            db_type,
            host,
            port,
            database,
            username,
            raw_url.as_deref(),
            BTreeMap::new(),
            ssh,
            None,
            false,
            env,
            color,
            password.is_some(),
        );
        batch.connections.push(ParsedCompetitorConnection {
            profile,
            password,
            source_type: CompetitorSourceType::TableplusJson,
            warnings: Vec::new(),
        });
    }

    Ok(batch)
}

// ============================================================================
// 4. HeidiSQL Portable `.txt` Settings Importer
// ============================================================================

/// Decodes HeidiSQL's shifted-hex password encoding (`hex_pairs + 1_hex_salt_char`) into `Zeroizing<String>`.
pub fn decode_heidisql_password(encoded: &str) -> Option<Zeroizing<String>> {
    let trimmed = encoded.trim();
    if trimmed.is_empty() {
        return None;
    }
    if trimmed.len() >= 3
        && trimmed.len() % 2 == 1
        && trimmed.bytes().all(|b| b.is_ascii_hexdigit())
    {
        let last_ch = &trimmed[trimmed.len() - 1..];
        if let Ok(salt) = u8::from_str_radix(last_ch, 16) {
            let body = &trimmed[..trimmed.len() - 1];
            let mut decoded = Zeroizing::new(Vec::with_capacity(body.len() / 2));
            let mut ok = true;
            for idx in (0..body.len()).step_by(2) {
                if let Ok(b) = u8::from_str_radix(&body[idx..idx + 2], 16) {
                    decoded.push(b.wrapping_sub(salt));
                } else {
                    ok = false;
                    break;
                }
            }
            if ok {
                if let Ok(s) = std::str::from_utf8(&decoded) {
                    if !s.is_empty() && is_plausible_password_text(s) {
                        return Some(Zeroizing::new(s.to_string()));
                    }
                }
            }
        }
    }
    Some(Zeroizing::new(trimmed.to_string()))
}

fn map_heidisql_net_type(net_type: u32) -> DbEngineType {
    match net_type {
        0..=2 => DbEngineType::MySql,
        3..=5 => DbEngineType::SqlServer,
        6 | 7 => DbEngineType::PostgreSql,
        8 => DbEngineType::Sqlite,
        _ => DbEngineType::MySql,
    }
}

pub fn parse_heidisql_txt(content: &str, default_env: Option<EnvLevel>) -> CoreResult<CompetitorParseBatch> {
    let mut sessions: BTreeMap<String, BTreeMap<String, String>> = BTreeMap::new();

    for raw_line in content.lines() {
        let line = raw_line.trim().trim_start_matches('\u{FEFF}');
        if line.is_empty() || line.starts_with('#') || line.starts_with(';') {
            continue;
        }
        let (full_key, value) = if let Some((lhs, rest)) = line.split_once("<|||>") {
            let val = match rest.split_once("<|||>") {
                Some((_, v)) => v,
                None => rest,
            };
            (lhs.trim(), val.trim())
        } else if let Some((lhs, rhs)) = line.split_once('=') {
            (lhs.trim(), rhs.trim())
        } else {
            continue;
        };

        let norm_key = full_key.replace('/', "\\");
        let Some(after_servers) = norm_key
            .strip_prefix("Servers\\")
            .or_else(|| norm_key.strip_prefix("servers\\"))
        else {
            continue;
        };
        let Some((session_path, prop_name)) = after_servers.rsplit_once('\\') else {
            continue;
        };
        if session_path.trim().is_empty() || prop_name.trim().is_empty() {
            continue;
        }
        sessions
            .entry(session_path.trim().to_string())
            .or_default()
            .insert(prop_name.trim().to_ascii_lowercase(), value.to_string());
    }

    let mut batch = CompetitorParseBatch::default();
    let env = default_env.unwrap_or(EnvLevel::Unknown);

    for (session_name, props) in sessions {
        let is_folder_only = props.get("folder").is_some_and(|v| v == "1")
            && !props.contains_key("host")
            && !props.contains_key("library");
        if is_folder_only || (!props.contains_key("host") && !props.contains_key("databases") && !props.contains_key("library")) {
            continue;
        }

        let net_type = props
            .get("nettype")
            .and_then(|s| s.parse::<u32>().ok())
            .unwrap_or(0);
        let db_type = map_heidisql_net_type(net_type);
        let host = props.get("host").cloned().filter(|s| !s.is_empty());
        let port = props.get("port").and_then(|p| p.parse::<u16>().ok());
        let database = props
            .get("databases")
            .or_else(|| props.get("database"))
            .or_else(|| props.get("library"))
            .map(|d| d.split(';').next().unwrap_or(d).trim().to_string())
            .filter(|s| !s.is_empty());
        let username = props.get("user").cloned().filter(|s| !s.is_empty());
        let password = props
            .get("password")
            .and_then(|raw| decode_heidisql_password(raw));

        let ssh = props
            .get("sshhost")
            .filter(|s| !s.trim().is_empty())
            .map(|sh| SshTunnelConfig {
                id: None,
                config_name: None,
                host: sh.trim().to_string(),
                port: props
                    .get("sshport")
                    .and_then(|p| p.parse::<u16>().ok())
                    .unwrap_or(22),
                username: props.get("sshuser").cloned().unwrap_or_default(),
                auth_type: "password".to_string(),
                key_file: None,
                local_port: None,
                enabled: true,
                password: None,
                passphrase: None,
                ssh_jump_hosts: Vec::new(),
                use_ssh_agent: false,
                proxy_url: None,
                keepalive_secs: None,
            });

        let display_name = session_name.replace('\\', " / ");
        let profile = build_competitor_profile(
            CompetitorSourceType::HeidisqlTxt,
            display_name,
            Some(format!("heidisql:{session_name}")),
            db_type,
            host,
            port,
            database,
            username,
            None,
            BTreeMap::new(),
            ssh,
            None,
            false,
            env,
            None,
            password.is_some(),
        );
        batch.connections.push(ParsedCompetitorConnection {
            profile,
            password,
            source_type: CompetitorSourceType::HeidisqlTxt,
            warnings: Vec::new(),
        });
    }

    Ok(batch)
}

// ============================================================================
// 5. `.env` / `docker-compose.yml` / JDBC / DSN URI Batch Parser
// ============================================================================

fn looks_like_dsn_or_jdbc_uri(raw: &str) -> bool {
    let low = raw.trim().to_ascii_lowercase();
    low.starts_with("jdbc:")
        || low.starts_with("postgres://")
        || low.starts_with("postgresql://")
        || low.starts_with("mysql://")
        || low.starts_with("mariadb://")
        || low.starts_with("tidb://")
        || low.starts_with("redis://")
        || low.starts_with("rediss://")
        || low.starts_with("mongodb://")
        || low.starts_with("mongodb+srv://")
        || low.starts_with("mssql://")
        || low.starts_with("sqlserver://")
        || low.starts_with("clickhouse://")
        || low.starts_with("sqlite://")
}

fn parse_single_dsn_or_jdbc(
    label_hint: Option<&str>,
    raw_uri: &str,
    env: EnvLevel,
) -> CoreResult<ParsedCompetitorConnection> {
    let trimmed = raw_uri.trim().trim_matches(|c| c == '"' || c == '\'');
    let low = trimmed.to_ascii_lowercase();

    // Normalize `mssql://` -> `sqlserver://` and `mongodb+srv://` -> `mongodb://` for URL parser if needed
    let normalized_for_parse = if let Some(rest) = trimmed.strip_prefix("mssql://").or_else(|| trimmed.strip_prefix("MSSQL://")) {
        format!("sqlserver://{rest}")
    } else if let Some(rest) = trimmed.strip_prefix("mongodb+srv://").or_else(|| trimmed.strip_prefix("MONGODB+SRV://")) {
        format!("mongodb://{rest}")
    } else if let Some(rest) = trimmed.strip_prefix("rediss://").or_else(|| trimmed.strip_prefix("REDISS://")) {
        format!("redis://{rest}")
    } else {
        trimmed.to_string()
    };

    if let Ok(parsed) = parse_connection_url(&normalized_for_parse, None, None) {
        let username = parsed
            .username
            .as_deref()
            .map(|u| percent_decode_str(u).as_str().to_string());
        let mut password = parsed
            .password
            .as_deref()
            .filter(|p| !p.is_empty())
            .map(percent_decode_str);
        if password.is_none() {
            for (k, v) in &parsed.params {
                if is_sensitive_property_key(k) && !v.is_empty() {
                    password = Some(percent_decode_str(v));
                    break;
                }
            }
        }
        let ssl = if low.starts_with("rediss://")
            || parsed
                .params
                .get("sslmode")
                .is_some_and(|m| !m.eq_ignore_ascii_case("disable"))
            || parsed
                .params
                .get("ssl")
                .is_some_and(|m| m.eq_ignore_ascii_case("true") || m == "1")
        {
            Some(SslConfig {
                enabled: true,
                ..Default::default()
            })
        } else {
            None
        };

        let name = label_hint
            .filter(|s| !s.trim().is_empty())
            .map(ToString::to_string)
            .unwrap_or_else(|| {
                format!(
                    "{}-{}",
                    parsed.db_type.as_pacer_db_type(),
                    parsed.host.as_deref().unwrap_or("local")
                )
            });

        let profile = build_competitor_profile(
            CompetitorSourceType::EnvOrDsn,
            name,
            None,
            parsed.db_type,
            parsed.host,
            parsed.port,
            parsed.database,
            username,
            Some(trimmed),
            parsed.params,
            None,
            ssl,
            false,
            env,
            None,
            password.is_some(),
        );
        return Ok(ParsedCompetitorConnection {
            profile,
            password,
            source_type: CompetitorSourceType::EnvOrDsn,
            warnings: Vec::new(),
        });
    }

    // Fallback generic URI breakdown: `scheme://[user[:pass]@]host[:port][/db]`
    let Some((scheme, rest)) = trimmed.split_once("://") else {
        return Err(CoreError::ParseError(format!("无法识别的数据库连接串: {}", sanitize_connection_url(trimmed))));
    };
    let db_type = DbEngineType::from_str_loose(scheme);
    let (before_q, _) = rest.split_once('?').unwrap_or((rest, ""));
    let (authority, path_db) = before_q.split_once('/').unwrap_or((before_q, ""));
    let (userinfo_opt, host_port) = match authority.rsplit_once('@') {
        Some((u, hp)) => (Some(u), hp),
        None => (None, authority),
    };
    let (username, password) = match userinfo_opt {
        Some(ui) => match ui.split_once(':') {
            Some((u, p)) => (
                if u.is_empty() { None } else { Some(percent_decode_str(u).as_str().to_string()) },
                if p.is_empty() { None } else { Some(percent_decode_str(p)) },
            ),
            None => (Some(percent_decode_str(ui).as_str().to_string()), None),
        },
        None => (None, None),
    };
    let (host_str, port) = match host_port.rsplit_once(':') {
        Some((h, p)) if p.parse::<u16>().is_ok() => (h, p.parse::<u16>().ok()),
        _ => (host_port, None),
    };
    let host = if host_str.trim().is_empty() {
        None
    } else {
        Some(host_str.trim().to_string())
    };
    let database = if path_db.trim().is_empty() {
        None
    } else {
        Some(path_db.trim().to_string())
    };
    let name = label_hint
        .filter(|s| !s.trim().is_empty())
        .map(ToString::to_string)
        .unwrap_or_else(|| format!("{}-{}", db_type.as_pacer_db_type(), host.as_deref().unwrap_or("local")));
    let profile = build_competitor_profile(
        CompetitorSourceType::EnvOrDsn,
        name,
        None,
        db_type,
        host,
        port,
        database,
        username,
        Some(trimmed),
        BTreeMap::new(),
        None,
        None,
        false,
        env,
        None,
        password.is_some(),
    );
    Ok(ParsedCompetitorConnection {
        profile,
        password,
        source_type: CompetitorSourceType::EnvOrDsn,
        warnings: Vec::new(),
    })
}

fn unquote_env_val(raw: &str) -> String {
    let t = raw.trim();
    if (t.starts_with('"') && t.ends_with('"') && t.len() >= 2)
        || (t.starts_with('\'') && t.ends_with('\'') && t.len() >= 2)
    {
        return t[1..t.len() - 1].to_string();
    }
    // Strip trailing inline ` # comment` when unquoted
    if let Some(idx) = t.find(" #") {
        return t[..idx].trim().to_string();
    }
    t.to_string()
}

#[derive(Debug, Default)]
struct ComposeServiceDraft {
    name: String,
    image: Option<String>,
    command: Option<String>,
    ports: Vec<String>,
    env: BTreeMap<String, String>,
}

fn infer_engine_from_compose_image(image: &str, service_name: &str) -> Option<DbEngineType> {
    let low = format!("{} {}", image.to_ascii_lowercase(), service_name.to_ascii_lowercase());
    if low.contains("mariadb") {
        Some(DbEngineType::MariaDb)
    } else if low.contains("tidb") {
        Some(DbEngineType::TiDb)
    } else if low.contains("oceanbase") {
        Some(DbEngineType::OceanBase)
    } else if low.contains("postgres") || low.contains("postgis") || low.contains("timescale") || low.contains("pgvector") {
        Some(DbEngineType::PostgreSql)
    } else if low.contains("mysql") || low.contains("percona") {
        Some(DbEngineType::MySql)
    } else if low.contains("redis") || low.contains("valkey") || low.contains("keydb") {
        Some(DbEngineType::Redis)
    } else if low.contains("mongo") {
        Some(DbEngineType::MongoDb)
    } else if low.contains("mssql") || low.contains("sqlserver") {
        Some(DbEngineType::SqlServer)
    } else if low.contains("clickhouse") {
        Some(DbEngineType::ClickHouse)
    } else if low.contains("oracle") {
        Some(DbEngineType::Oracle)
    } else {
        None
    }
}

fn extract_host_port_from_compose_ports(ports: &[String], default_container_port: Option<u16>) -> Option<u16> {
    for raw in ports {
        let clean = raw
            .trim()
            .trim_matches(|c| c == '"' || c == '\'')
            .split('/')
            .next()
            .unwrap_or("");
        let parts: Vec<&str> = clean.split(':').collect();
        match parts.as_slice() {
            [host_p, _container_p] => {
                if let Ok(hp) = host_p.trim().parse::<u16>() {
                    return Some(hp);
                }
            }
            [_bind_ip, host_p, _container_p] => {
                if let Ok(hp) = host_p.trim().parse::<u16>() {
                    return Some(hp);
                }
            }
            _ => {}
        }
    }
    default_container_port
}

fn parse_docker_compose_yaml(content: &str, env: EnvLevel) -> CompetitorParseBatch {
    let mut batch = CompetitorParseBatch::default();
    let mut in_services = false;
    let mut services_indent = 0usize;
    let mut service_indent: Option<usize> = None;
    let mut current_service: Option<ComposeServiceDraft> = None;
    let mut current_section: Option<(&'static str, usize)> = None;

    let flush_service = |svc: ComposeServiceDraft, out: &mut CompetitorParseBatch| {
        // 1. Any explicit DSN URLs in service environment
        for (k, v) in &svc.env {
            if looks_like_dsn_or_jdbc_uri(v) {
                if let Ok(conn) = parse_single_dsn_or_jdbc(Some(&format!("{}:{k}", svc.name)), v, env) {
                    out.connections.push(conn);
                }
            }
        }
        // 2. Database container service itself (from image)
        let Some(ref img) = svc.image else {
            return;
        };
        let Some(db_type) = infer_engine_from_compose_image(img, &svc.name) else {
            return;
        };
        let port = extract_host_port_from_compose_ports(&svc.ports, db_type.default_port());
        let (username, pwd_str, database) = match db_type {
            DbEngineType::PostgreSql => (
                svc.env
                    .get("POSTGRES_USER")
                    .cloned()
                    .or_else(|| Some("postgres".to_string())),
                svc.env.get("POSTGRES_PASSWORD").cloned(),
                svc.env
                    .get("POSTGRES_DB")
                    .cloned()
                    .or_else(|| svc.env.get("POSTGRES_USER").cloned())
                    .or_else(|| Some("postgres".to_string())),
            ),
            DbEngineType::MySql | DbEngineType::MariaDb | DbEngineType::TiDb => {
                let user = svc
                    .env
                    .get("MYSQL_USER")
                    .or_else(|| svc.env.get("MARIADB_USER"))
                    .cloned()
                    .or_else(|| Some("root".to_string()));
                let pwd = if user.as_deref() == Some("root") {
                    svc.env
                        .get("MYSQL_ROOT_PASSWORD")
                        .or_else(|| svc.env.get("MARIADB_ROOT_PASSWORD"))
                        .or_else(|| svc.env.get("MYSQL_PASSWORD"))
                        .cloned()
                } else {
                    svc.env
                        .get("MYSQL_PASSWORD")
                        .or_else(|| svc.env.get("MARIADB_PASSWORD"))
                        .or_else(|| svc.env.get("MYSQL_ROOT_PASSWORD"))
                        .cloned()
                };
                let db = svc
                    .env
                    .get("MYSQL_DATABASE")
                    .or_else(|| svc.env.get("MARIADB_DATABASE"))
                    .cloned();
                (user, pwd, db)
            }
            DbEngineType::MongoDb => (
                svc.env.get("MONGO_INITDB_ROOT_USERNAME").cloned(),
                svc.env.get("MONGO_INITDB_ROOT_PASSWORD").cloned(),
                svc.env
                    .get("MONGO_INITDB_DATABASE")
                    .cloned()
                    .or_else(|| Some("admin".to_string())),
            ),
            DbEngineType::SqlServer => (
                Some("sa".to_string()),
                svc.env
                    .get("MSSQL_SA_PASSWORD")
                    .or_else(|| svc.env.get("SA_PASSWORD"))
                    .cloned(),
                Some("master".to_string()),
            ),
            DbEngineType::Redis => {
                let mut pwd = svc.env.get("REDIS_PASSWORD").cloned();
                if pwd.is_none() {
                    if let Some(ref cmd) = svc.command {
                        let toks: Vec<&str> = cmd.split_whitespace().collect();
                        for w in toks.windows(2) {
                            if w[0] == "--requirepass" {
                                pwd = Some(unquote_env_val(w[1]));
                            }
                        }
                    }
                }
                (None, pwd, Some("0".to_string()))
            }
            _ => (
                svc.env.get("CLICKHOUSE_USER").cloned(),
                svc.env.get("CLICKHOUSE_PASSWORD").cloned(),
                svc.env.get("CLICKHOUSE_DB").cloned(),
            ),
        };

        let password = pwd_str.filter(|s| !s.is_empty()).map(Zeroizing::new);
        let profile = build_competitor_profile(
            CompetitorSourceType::EnvOrDsn,
            format!("compose-{}", svc.name),
            Some(format!("compose:{}", svc.name)),
            db_type,
            Some("127.0.0.1".to_string()),
            port,
            database,
            username,
            None,
            BTreeMap::new(),
            None,
            None,
            false,
            env,
            None,
            password.is_some(),
        );
        out.connections.push(ParsedCompetitorConnection {
            profile,
            password,
            source_type: CompetitorSourceType::EnvOrDsn,
            warnings: Vec::new(),
        });
    };

    for raw_line in content.lines() {
        let trimmed = raw_line.trim();
        if trimmed.is_empty() || trimmed.starts_with('#') {
            continue;
        }
        let indent = raw_line.chars().take_while(|c| *c == ' ').count();

        if !in_services {
            if trimmed == "services:" || trimmed.starts_with("services:") {
                in_services = true;
                services_indent = indent;
            }
            continue;
        }

        if indent <= services_indent && !trimmed.starts_with('-') {
            if let Some(svc) = current_service.take() {
                flush_service(svc, &mut batch);
            }
            in_services = trimmed == "services:";
            service_indent = None;
            current_section = None;
            continue;
        }

        let svc_ind = *service_indent.get_or_insert(indent);
        if indent == svc_ind && trimmed.ends_with(':') && !trimmed.starts_with('-') {
            if let Some(prev) = current_service.take() {
                flush_service(prev, &mut batch);
            }
            let sname = trimmed.trim_end_matches(':').trim().to_string();
            current_service = Some(ComposeServiceDraft {
                name: sname,
                ..Default::default()
            });
            current_section = None;
            continue;
        }

        let Some(ref mut svc) = current_service else {
            continue;
        };

        if let Some((_, sec_indent)) = current_section {
            if indent <= sec_indent && !trimmed.starts_with('-') {
                current_section = None;
            }
        }

        if let Some((sec_kind, _)) = current_section {
            match sec_kind {
                "ports" => {
                    if let Some(item) = trimmed.strip_prefix('-') {
                        svc.ports.push(unquote_env_val(item));
                        continue;
                    }
                }
                "environment" => {
                    if let Some(item) = trimmed.strip_prefix('-') {
                        if let Some((k, v)) = item.split_once('=') {
                            svc.env.insert(k.trim().to_string(), unquote_env_val(v));
                        }
                        continue;
                    } else if let Some((k, v)) = trimmed.split_once(':') {
                        svc.env.insert(k.trim().to_string(), unquote_env_val(v));
                        continue;
                    }
                }
                _ => {}
            }
        }

        if trimmed == "ports:" {
            current_section = Some(("ports", indent));
        } else if trimmed == "environment:" {
            current_section = Some(("environment", indent));
        } else if let Some(rest) = trimmed.strip_prefix("image:") {
            svc.image = Some(unquote_env_val(rest));
        } else if let Some(rest) = trimmed.strip_prefix("command:") {
            svc.command = Some(unquote_env_val(rest));
        }
    }

    if let Some(svc) = current_service.take() {
        flush_service(svc, &mut batch);
    }

    batch
}

pub fn parse_env_compose_or_dsn(
    content: &str,
    default_env: Option<EnvLevel>,
) -> CoreResult<CompetitorParseBatch> {
    let env = default_env.unwrap_or(EnvLevel::Dev);
    let trimmed = content.trim();
    if trimmed.is_empty() {
        return Ok(CompetitorParseBatch::default());
    }

    // Detect `docker-compose.yml` when `services:` block is present
    if trimmed.lines().any(|l| {
        let t = l.trim();
        t == "services:" && !l.contains('=')
    }) {
        let compose_batch = parse_docker_compose_yaml(trimmed, env);
        if !compose_batch.connections.is_empty() {
            return Ok(compose_batch);
        }
    }

    let mut batch = CompetitorParseBatch::default();
    let mut env_vars: BTreeMap<String, Zeroizing<String>> = BTreeMap::new();

    for raw_line in trimmed.lines() {
        let line = raw_line.trim().trim_start_matches('\u{FEFF}');
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        // Standalone URI line
        if looks_like_dsn_or_jdbc_uri(line) {
            match parse_single_dsn_or_jdbc(None, line, env) {
                Ok(conn) => batch.connections.push(conn),
                Err(e) => {
                    batch.skipped_count += 1;
                    batch.warnings.push(e.to_string());
                }
            }
            continue;
        }

        // `.env` assignment (`[export ]KEY=VALUE`)
        let stripped = line.strip_prefix("export ").unwrap_or(line).trim();
        if let Some((k, v)) = stripped.split_once('=') {
            let key = k.trim();
            if !key.is_empty()
                && key
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'.')
            {
                let val = unquote_env_val(v);
                if looks_like_dsn_or_jdbc_uri(&val) {
                    match parse_single_dsn_or_jdbc(Some(key), &val, env) {
                        Ok(conn) => batch.connections.push(conn),
                        Err(e) => {
                            batch.skipped_count += 1;
                            batch.warnings.push(e.to_string());
                        }
                    }
                } else {
                    env_vars.insert(key.to_ascii_uppercase(), Zeroizing::new(val));
                }
            }
        }
    }

    // Synthesize component-based `.env` connections (`DB_HOST`/`DB_PORT`/`DB_USER`/`DB_PASSWORD`/`DB_NAME`
    // as well as `POSTGRES_*`, `MYSQL_*`, `REDIS_*`)
    type EnvComponentGroup<'a> = (
        &'a str,
        &'a str,
        &'a [&'a str],
        &'a [&'a str],
        &'a [&'a str],
        &'a [&'a str],
        &'a [&'a str],
    );
    let component_groups: &[EnvComponentGroup<'_>] = &[
        (
            "env-db",
            "DB_CONNECTION",
            &["DB_HOST", "DATABASE_HOST"],
            &["DB_PORT", "DATABASE_PORT"],
            &["DB_USER", "DB_USERNAME", "DATABASE_USER"],
            &["DB_PASSWORD", "DB_PASS", "DATABASE_PASSWORD"],
            &["DB_NAME", "DB_DATABASE", "DATABASE_NAME"],
        ),
        (
            "env-postgres",
            "postgresql",
            &["POSTGRES_HOST", "PGHOST"],
            &["POSTGRES_PORT", "PGPORT"],
            &["POSTGRES_USER", "PGUSER"],
            &["POSTGRES_PASSWORD", "PGPASSWORD"],
            &["POSTGRES_DB", "PGDATABASE"],
        ),
        (
            "env-mysql",
            "mysql",
            &["MYSQL_HOST"],
            &["MYSQL_PORT"],
            &["MYSQL_USER"],
            &["MYSQL_PASSWORD", "MYSQL_ROOT_PASSWORD"],
            &["MYSQL_DATABASE", "MYSQL_DB"],
        ),
        (
            "env-redis",
            "redis",
            &["REDIS_HOST"],
            &["REDIS_PORT"],
            &["REDIS_USER", "REDIS_USERNAME"],
            &["REDIS_PASSWORD"],
            &["REDIS_DB"],
        ),
    ];

    let pick_var = |keys: &[&str]| -> Option<Zeroizing<String>> {
        for &k in keys {
            if let Some(v) = env_vars.get(k) {
                if !v.trim().is_empty() {
                    return Some(v.clone());
                }
            }
        }
        None
    };

    for (label, engine_key_or_hint, h_keys, p_keys, u_keys, pw_keys, db_keys) in component_groups {
        let host = pick_var(h_keys).map(|z| z.as_str().to_string());
        let db = pick_var(db_keys).map(|z| z.as_str().to_string());
        if host.is_none() && (*label != "env-db" || db.is_none()) {
            continue;
        }
        let engine_raw = if *engine_key_or_hint == "DB_CONNECTION" {
            env_vars
                .get("DB_CONNECTION")
                .or_else(|| env_vars.get("DB_DRIVER"))
                .or_else(|| env_vars.get("DB_ENGINE"))
                .map(|z| z.as_str().to_string())
                .unwrap_or_else(|| {
                    match pick_var(p_keys).and_then(|z| z.trim().parse::<u16>().ok()) {
                        Some(5432) => "postgresql".to_string(),
                        Some(6379) => "redis".to_string(),
                        Some(27017) => "mongodb".to_string(),
                        Some(1433) => "sqlserver".to_string(),
                        _ => "mysql".to_string(),
                    }
                })
        } else {
            (*engine_key_or_hint).to_string()
        };
        let db_type = DbEngineType::from_str_loose(&engine_raw);
        let port = pick_var(p_keys).and_then(|z| z.trim().parse::<u16>().ok());
        let username = pick_var(u_keys).map(|z| z.as_str().to_string());
        let password = pick_var(pw_keys);

        let profile = build_competitor_profile(
            CompetitorSourceType::EnvOrDsn,
            (*label).to_string(),
            Some(format!("env:{label}:{}", host.as_deref().unwrap_or("local"))),
            db_type,
            host.or_else(|| Some("127.0.0.1".to_string())),
            port,
            db,
            username,
            None,
            BTreeMap::new(),
            None,
            None,
            false,
            env,
            None,
            password.is_some(),
        );
        batch.connections.push(ParsedCompetitorConnection {
            profile,
            password,
            source_type: CompetitorSourceType::EnvOrDsn,
            warnings: Vec::new(),
        });
    }

    Ok(batch)
}

/// Unified entry point dispatching across all 5 competitor import formats.
pub fn parse_competitor_connections(
    source_type: CompetitorSourceType,
    content: &str,
    auxiliary_local_xml: Option<&str>,
    default_env: Option<EnvLevel>,
) -> CoreResult<CompetitorParseBatch> {
    match source_type {
        CompetitorSourceType::NavicatNcx => parse_navicat_ncx(content, default_env),
        CompetitorSourceType::DatagripXml => {
            parse_datagrip_xml(content, auxiliary_local_xml, default_env)
        }
        CompetitorSourceType::TableplusJson => parse_tableplus_or_sequel(content, default_env),
        CompetitorSourceType::HeidisqlTxt => parse_heidisql_txt(content, default_env),
        CompetitorSourceType::EnvOrDsn => parse_env_compose_or_dsn(content, default_env),
    }
}

// ============================================================================
// 6. Safe Read-Only Competitor Config Auto-Discovery
// ============================================================================

/// Returns candidate root directories inspected during local competitor config discovery.
pub fn competitor_discovery_roots() -> Vec<PathBuf> {
    let mut roots = Vec::new();
    for var in ["APPDATA", "LOCALAPPDATA", "USERPROFILE", "HOME"] {
        if let Ok(val) = std::env::var(var) {
            let t = val.trim();
            if !t.is_empty() {
                roots.push(PathBuf::from(t));
            }
        }
    }
    roots
}

/// Scans standard local user directories in read-only mode for Navicat `.ncx`, DataGrip
/// `.idea/dataSources.xml`, TablePlus `Connections.json`, Sequel Ace `Favorites.plist`, and
/// HeidiSQL `portable_settings.txt` without panicking.
pub fn discover_competitor_config_files() -> Vec<CompetitorConfigCandidateDto> {
    let mut out = Vec::new();
    let mut seen = Vec::new();

    if let Ok(appdata) = std::env::var("APPDATA") {
        let ad = PathBuf::from(&appdata);
        for tp_sub in [
            ad.join("com.tinyapp.TablePlus").join("Data").join("Connections.json"),
            ad.join("TablePlus").join("Data").join("Connections.json"),
            ad.join("TablePlus").join("Connections.json"),
        ] {
            try_push_candidate(
                &tp_sub,
                CompetitorSourceType::TableplusJson,
                "TablePlus 本地连接配置",
                &mut seen,
                &mut out,
            );
        }
        for hs_sub in [
            ad.join("HeidiSQL").join("portable_settings.txt"),
            ad.join("HeidiSQL").join("settings.txt"),
        ] {
            try_push_candidate(
                &hs_sub,
                CompetitorSourceType::HeidisqlTxt,
                "HeidiSQL 本地会话配置",
                &mut seen,
                &mut out,
            );
        }
    }

    let home_dir = std::env::var("USERPROFILE")
        .ok()
        .or_else(|| std::env::var("HOME").ok())
        .map(PathBuf::from);

    if let Some(ref home) = home_dir {
        // macOS TablePlus & Sequel Ace Application Support locations
        let app_sup = home.join("Library").join("Application Support");
        for mac_tp in [
            app_sup
                .join("com.tinyapp.TablePlus")
                .join("Data")
                .join("Connections.json"),
            home.join("Library")
                .join("Containers")
                .join("com.tinyapp.TablePlus-setapp")
                .join("Data")
                .join("Application Support")
                .join("Data")
                .join("Connections.json"),
        ] {
            try_push_candidate(
                &mac_tp,
                CompetitorSourceType::TableplusJson,
                "TablePlus 本地连接配置",
                &mut seen,
                &mut out,
            );
        }
        for mac_sa in [
            home.join("Library")
                .join("Containers")
                .join("com.sequel-ace.sequel-ace")
                .join("Data")
                .join("Library")
                .join("Application Support")
                .join("Sequel Ace")
                .join("Data")
                .join("Favorites.plist"),
            app_sup.join("Sequel Pro").join("Data").join("Favorites.plist"),
        ] {
            try_push_candidate(
                &mac_sa,
                CompetitorSourceType::TableplusJson,
                "Sequel Ace 收藏连接配置",
                &mut seen,
                &mut out,
            );
        }

        // Linux XDG TablePlus
        let linux_tp = home
            .join(".local")
            .join("share")
            .join("tableplus")
            .join("Connections.json");
        try_push_candidate(
            &linux_tp,
            CompetitorSourceType::TableplusJson,
            "TablePlus 本地连接配置",
            &mut seen,
            &mut out,
        );

        // Shallow scan (depth <= 2) of Documents / Downloads / IdeaProjects / Projects for `.ncx`,
        // HeidiSQL `.txt`, and `.idea/dataSources.xml`
        for folder in [
            "Documents",
            "Downloads",
            "Desktop",
            "IdeaProjects",
            "DataGripProjects",
            "Projects",
        ] {
            let dir = home.join(folder);
            if dir.is_dir() {
                scan_user_dir_shallow(&dir, 0, &mut seen, &mut out);
            }
        }
    }

    out
}

fn scan_user_dir_shallow(
    dir: &Path,
    depth: usize,
    seen: &mut Vec<String>,
    out: &mut Vec<CompetitorConfigCandidateDto>,
) {
    if depth > 2 || out.len() >= 40 {
        return;
    }
    let idea_ds = dir.join(".idea").join("dataSources.xml");
    if idea_ds.is_file() {
        let proj_name = dir
            .file_name()
            .and_then(|s| s.to_str())
            .unwrap_or("Project");
        try_push_candidate(
            &idea_ds,
            CompetitorSourceType::DatagripXml,
            &format!("DataGrip / IntelliJ 数据源 ({proj_name})"),
            seen,
            out,
        );
    }

    let Ok(rd) = std::fs::read_dir(dir) else {
        return;
    };
    for entry in rd.flatten().take(120) {
        if out.len() >= 40 {
            break;
        }
        let Ok(ft) = entry.file_type() else {
            continue;
        };
        if ft.is_symlink() {
            continue;
        }
        let path = entry.path();
        if ft.is_file() {
            let fname = entry.file_name().to_string_lossy().to_string();
            let low = fname.to_ascii_lowercase();
            if low.ends_with(".ncx") {
                try_push_candidate(
                    &path,
                    CompetitorSourceType::NavicatNcx,
                    &format!("Navicat 导出连接文件 ({fname})"),
                    seen,
                    out,
                );
            } else if low == "datasources.xml" {
                try_push_candidate(
                    &path,
                    CompetitorSourceType::DatagripXml,
                    "DataGrip 数据源配置文件",
                    seen,
                    out,
                );
            } else if low == "portable_settings.txt"
                || (low.contains("heidisql") && low.ends_with(".txt"))
            {
                try_push_candidate(
                    &path,
                    CompetitorSourceType::HeidisqlTxt,
                    &format!("HeidiSQL 导出设置 ({fname})"),
                    seen,
                    out,
                );
            }
        } else if ft.is_dir() && depth < 2 {
            let dname = entry.file_name().to_string_lossy().to_string();
            if dname.starts_with('.') || dname.eq_ignore_ascii_case("node_modules") || dname.eq_ignore_ascii_case("target") {
                continue;
            }
            scan_user_dir_shallow(&path, depth + 1, seen, out);
        }
    }
}

fn try_push_candidate(
    path: &Path,
    source_type: CompetitorSourceType,
    label: &str,
    seen: &mut Vec<String>,
    out: &mut Vec<CompetitorConfigCandidateDto>,
) {
    let Ok(meta) = std::fs::metadata(path) else {
        return;
    };
    if !meta.is_file() || meta.len() == 0 || meta.len() > MAX_COMPETITOR_DISCOVERY_BYTES {
        return;
    }
    let norm = path.to_string_lossy().replace('\\', "/");
    if seen.iter().any(|s| s.eq_ignore_ascii_case(&norm)) {
        return;
    }
    seen.push(norm.clone());

    let detected_count_hint = std::fs::read_to_string(path)
        .ok()
        .and_then(|raw| parse_competitor_connections(source_type, &raw, None, None).ok())
        .map(|b| b.connections.len())
        .unwrap_or(0);
    if detected_count_hint == 0 {
        return;
    }

    out.push(CompetitorConfigCandidateDto {
        source_type,
        label: label.to_string(),
        file_path: norm,
        size_bytes: meta.len(),
        detected_count_hint,
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_sha1_fips_and_navicat_key_derivation() {
        // FIPS 180-4 test vector: SHA1("abc")
        let abc = sha1_digest(b"abc");
        assert_eq!(
            encode_hex_upper(&abc),
            "A9993E364706816ABA3E25717850C26C9CD0D89D"
        );
        // Multi-block > 56 bytes test vector
        let long_msg =
            b"abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq";
        assert_eq!(
            encode_hex_upper(&sha1_digest(long_msg)),
            "84983E441C3BD26EBAAE4AA1F95129E5E54670F1"
        );
    }

    #[test]
    fn test_blowfish_schneier_official_test_vectors() {
        let bf_zero = BlowfishCipher::new(&[0x00; 8]).unwrap();
        let enc_zero = bf_zero.encrypt_block([0x00; 8]);
        assert_eq!(encode_hex_upper(&enc_zero), "4EF997456198DD78");
        assert_eq!(bf_zero.decrypt_block(enc_zero), [0x00; 8]);

        let bf_ff = BlowfishCipher::new(&[0xFF; 8]).unwrap();
        let enc_ff = bf_ff.encrypt_block([0xFF; 8]);
        assert_eq!(encode_hex_upper(&enc_ff), "51866FD5B85ECB8A");
        assert_eq!(bf_ff.decrypt_block(enc_ff), [0xFF; 8]);

        let key3 = decode_hex_bytes("3000000000000000").unwrap();
        let pt3_vec = decode_hex_bytes("1000000000000001").unwrap();
        let mut pt3 = [0u8; 8];
        pt3.copy_from_slice(&pt3_vec);
        let bf3 = BlowfishCipher::new(&key3).unwrap();
        let enc3 = bf3.encrypt_block(pt3);
        assert_eq!(encode_hex_upper(&enc3), "7D856F9A613063F2");
        assert_eq!(bf3.decrypt_block(enc3), pt3);
    }

    #[test]
    fn test_navicat_v11_known_vector_and_multi_block_roundtrip() {
        // Famous real Navicat 11 vector: "123456" <-> "15057D7BA390"
        assert_eq!(encrypt_navicat_v11_password("123456"), "15057D7BA390");
        let dec = decrypt_navicat_v11_password("15057D7BA390").unwrap();
        assert_eq!(dec.as_str(), "123456");

        // Multi-block + partial tail + symbols/UTF-8 roundtrip
        for sample in [
            "p@ssw0rd!",
            "Exactly8",
            "ExactlySixteen16",
            "LongNavicat11#Secret$With!29B",
            "中文密码#2027",
        ] {
            let ct = encrypt_navicat_v11_password(sample);
            let pt = decrypt_navicat_v11_password(&ct).unwrap();
            assert_eq!(pt.as_str(), sample);
            let auto_pt = decrypt_navicat_password_auto(&ct, Some("1.1")).unwrap();
            assert_eq!(auto_pt.as_str(), sample);
        }
    }

    #[test]
    fn test_navicat_v12_aes128_cbc_roundtrip_and_auto_detect() {
        for sample in [
            "123456",
            "Navicat12_Prod#Secret!2027",
            "16BytesExactPass",
            "32BytesExactPasswordForNavicat12",
        ] {
            let ct = encrypt_navicat_v12_password(sample);
            assert!(ct.len().is_multiple_of(32));
            let dec = decrypt_navicat_v12_password(&ct).unwrap();
            assert_eq!(dec.as_str(), sample);
            let auto_dec = decrypt_navicat_password_auto(&ct, Some("1.2")).unwrap();
            assert_eq!(auto_dec.as_str(), sample);
        }
    }

    #[test]
    fn test_parse_navicat_ncx_v11_and_v12_zero_profile_secret_leak() {
        let v11_pwd = encrypt_navicat_v11_password("LegacyV11#Pwd");
        let v12_pwd = encrypt_navicat_v12_password("ModernV12#Secret!");
        let xml = format!(
            r#"<?xml version="1.0" encoding="UTF-8"?>
<Connections Ver="1.2">
  <Connection ConnectionName="Orders-MySQL" ConnType="MYSQL" Host="10.10.1.5" Port="3306" Database="orders_db" UserName="app_rw" Password="{v11_pwd}" SSH="true" SSH_Host="jump.corp" SSH_Port="2222" SSH_UserName="ops" SSL="true" />
  <Connection ConnectionName="Analytics-PG" ConnType="PGSQL" Host="pg.corp" Port="5432" InitialDatabase="dw" UserName="bi_user" Password="{v12_pwd}" />
</Connections>"#
        );
        let batch = parse_navicat_ncx(&xml, Some(EnvLevel::Prod)).unwrap();
        assert_eq!(batch.connections.len(), 2);

        let c0 = &batch.connections[0];
        assert_eq!(c0.profile.name, "Orders-MySQL");
        assert_eq!(c0.profile.db_type, DbEngineType::MySql);
        assert_eq!(c0.profile.env, EnvLevel::Prod);
        assert_eq!(c0.password.as_ref().unwrap().as_str(), "LegacyV11#Pwd");

        let c1 = &batch.connections[1];
        assert_eq!(c1.profile.db_type, DbEngineType::PostgreSql);
        assert_eq!(c1.password.as_ref().unwrap().as_str(), "ModernV12#Secret!");

        // Serialize profiles to JSON and verify ZERO plaintext password leak anywhere
        let serialized = serde_json::to_string(&vec![&c0.profile, &c1.profile]).unwrap();
        assert!(!serialized.contains("LegacyV11#Pwd"));
        assert!(!serialized.contains("ModernV12#Secret!"));
    }

    #[test]
    fn test_parse_datagrip_xml_and_local_xml_merge() {
        let ds_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
<project version="4">
  <component name="DataSourceManagerImpl" format="xml" multifile-model="true">
    <data-source source="LOCAL" name="core-pg" uuid="dg-uuid-001">
      <driver-ref>postgresql</driver-ref>
      <jdbc-driver>org.postgresql.Driver</jdbc-driver>
      <jdbc-url>jdbc:postgresql://pg-prod.internal:5432/core_ledger?password=InlineUrlSecret99</jdbc-url>
      <driver-properties>
        <property name="ApplicationName" value="Studio" />
      </driver-properties>
    </data-source>
  </component>
</project>"#;

        let local_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
<project version="4">
  <component name="DataSourceStorageLocal">
    <data-source name="core-pg" uuid="dg-uuid-001">
      <user-name>ledger_admin</user-name>
      <read-only>true</read-only>
      <color>Rose</color>
    </data-source>
  </component>
</project>"#;

        let batch = parse_datagrip_xml(ds_xml, Some(local_xml), None).unwrap();
        assert_eq!(batch.connections.len(), 1);
        let item = &batch.connections[0];
        assert_eq!(item.profile.name, "core-pg");
        assert_eq!(item.profile.db_type, DbEngineType::PostgreSql);
        assert_eq!(item.profile.env, EnvLevel::Prod); // Rose -> Prod
        assert!(!item.profile.capabilities.can_dml); // read-only
        assert_eq!(
            item.password.as_ref().unwrap().as_str(),
            "InlineUrlSecret99"
        );

        let json_str = serde_json::to_string(&item.profile).unwrap();
        assert!(!json_str.contains("InlineUrlSecret99"));
        assert!(json_str.contains("ledger_admin"));
    }

    #[test]
    fn test_parse_tableplus_json_and_sequel_ace_plist() {
        let tp_json = r#"{
            "Connections": [
                {
                    "ID": "tp-1",
                    "ConnectionName": "TP-Redis-Cache",
                    "Driver": "Redis",
                    "ServerAddress": "10.0.2.9",
                    "ServerPort": 6380,
                    "DatabaseName": "2",
                    "DatabasePassword": "Redis#VaultPwd",
                    "Environment": "testing"
                }
            ]
        }"#;
        let tp_batch = parse_tableplus_or_sequel(tp_json, None).unwrap();
        assert_eq!(tp_batch.connections.len(), 1);
        assert_eq!(tp_batch.connections[0].profile.db_type, DbEngineType::Redis);
        assert_eq!(tp_batch.connections[0].profile.env, EnvLevel::Test);
        assert_eq!(
            tp_batch.connections[0].password.as_ref().unwrap().as_str(),
            "Redis#VaultPwd"
        );
        assert!(!serde_json::to_string(&tp_batch.connections[0].profile)
            .unwrap()
            .contains("Redis#VaultPwd"));

        let plist_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>Favorites</key>
  <array>
    <dict>
      <key>id</key><integer>101</integer>
      <key>name</key><string>Sequel-Shop</string>
      <key>host</key><string>192.168.1.20</string>
      <key>port</key><integer>3307</integer>
      <key>user</key><string>shop_user</string>
      <key>database</key><string>shop</string>
      <key>password</key><string>SeqSecret#1</string>
    </dict>
  </array>
</dict>
</plist>"#;
        let sa_batch = parse_tableplus_or_sequel(plist_xml, None).unwrap();
        assert_eq!(sa_batch.connections.len(), 1);
        assert_eq!(sa_batch.connections[0].profile.name, "Sequel-Shop");
        assert_eq!(
            sa_batch.connections[0].password.as_ref().unwrap().as_str(),
            "SeqSecret#1"
        );
    }

    #[test]
    fn test_parse_heidisql_portable_txt_and_shifted_hex_password() {
        // Encode "Abc123" with HeidiSQL shift salt = 5 -> 'A'(0x41+5=0x46), 'b'(0x62+5=0x67), ... + '5'
        let raw_pw = "Abc!9";
        let salt: u8 = 5;
        let mut heidi_hex = String::new();
        for &b in raw_pw.as_bytes() {
            use std::fmt::Write as _;
            let _ = write!(heidi_hex, "{:02X}", b.wrapping_add(salt));
        }
        heidi_hex.push('5');

        let txt = format!(
            "Servers\\ProdCluster\\ERP-MSSQL\\Host<|||>1<|||>10.20.0.8\n\
             Servers\\ProdCluster\\ERP-MSSQL\\NetType<|||>3<|||>3\n\
             Servers\\ProdCluster\\ERP-MSSQL\\Port<|||>1<|||>1433\n\
             Servers\\ProdCluster\\ERP-MSSQL\\User<|||>1<|||>sa\n\
             Servers\\ProdCluster\\ERP-MSSQL\\Password<|||>1<|||>{heidi_hex}\n\
             Servers\\ProdCluster\\ERP-MSSQL\\Databases<|||>1<|||>erp_main;erp_archive\n"
        );

        let batch = parse_heidisql_txt(&txt, None).unwrap();
        assert_eq!(batch.connections.len(), 1);
        let c = &batch.connections[0];
        assert_eq!(c.profile.db_type, DbEngineType::SqlServer);
        assert_eq!(c.profile.fingerprint.database.as_deref(), Some("erp_main"));
        assert_eq!(c.password.as_ref().unwrap().as_str(), "Abc!9");
    }

    #[test]
    fn test_parse_env_dsn_and_docker_compose_batches() {
        let env_and_dsn = r#"
# Application .env + DSN batch
DATABASE_URL="postgres://pg_app:S3cr3t%40Pg@db.internal:5432/billing?sslmode=require"
REDIS_URL=redis://:R3disPass!@cache.internal:6379/1
mongodb://mongo_admin:M0ngoPwd@mongo.internal:27017/events
mssql://sa:MsSql#2027@sql.internal:1433/warehouse
jdbc:mysql://mysql.internal:3306/crm?user=crm_u&password=CrmJdbcPwd

DB_CONNECTION=mysql
DB_HOST=10.8.0.12
DB_PORT=3308
DB_USER=laravel
DB_PASSWORD=LaravelEnvSecret!
DB_NAME=portal_prod
"#;
        let batch = parse_env_compose_or_dsn(env_and_dsn, None).unwrap();
        assert_eq!(batch.connections.len(), 6);
        assert_eq!(
            batch.connections[0].password.as_ref().unwrap().as_str(),
            "S3cr3t@Pg"
        );
        assert_eq!(
            batch.connections[5].password.as_ref().unwrap().as_str(),
            "LaravelEnvSecret!"
        );
        let dump = serde_json::to_string(
            &batch
                .connections
                .iter()
                .map(|c| &c.profile)
                .collect::<Vec<_>>(),
        )
        .unwrap();
        for secret in [
            "S3cr3t@Pg",
            "S3cr3t%40Pg",
            "R3disPass!",
            "M0ngoPwd",
            "MsSql#2027",
            "CrmJdbcPwd",
            "LaravelEnvSecret!",
        ] {
            assert!(!dump.contains(secret), "leaked secret: {secret}");
        }

        let compose_yml = r#"
version: "3.9"
services:
  postgres:
    image: postgres:16-alpine
    ports:
      - "15432:5432"
    environment:
      POSTGRES_USER: dev_pg
      POSTGRES_PASSWORD: ComposePgSecret!
      POSTGRES_DB: app_dev
  cache:
    image: redis:7
    command: redis-server --requirepass ComposeRedisSecret!
    ports:
      - "16379:6379"
"#;
        let cbatch = parse_env_compose_or_dsn(compose_yml, None).unwrap();
        assert_eq!(cbatch.connections.len(), 2);
        assert_eq!(cbatch.connections[0].profile.fingerprint.port, Some(15432));
        assert_eq!(
            cbatch.connections[0].password.as_ref().unwrap().as_str(),
            "ComposePgSecret!"
        );
        assert_eq!(cbatch.connections[1].profile.fingerprint.port, Some(16379));
        assert_eq!(
            cbatch.connections[1].password.as_ref().unwrap().as_str(),
            "ComposeRedisSecret!"
        );
    }

    #[test]
    fn test_navicat_empty_and_invalid_hex_graceful_handling() {
        assert_eq!(decrypt_navicat_v11_password("").unwrap().as_str(), "");
        assert_eq!(decrypt_navicat_v12_password("").unwrap().as_str(), "");
        assert!(decrypt_navicat_v11_password("123").is_err());
        assert!(decrypt_navicat_v12_password("15057D7BA390").is_err());
    }

    #[test]
    fn test_datagrip_sensitive_driver_property_password_extraction() {
        let xml = r#"<project version="4"><component name="DataSourceManagerImpl">
            <data-source name="ora-fin" uuid="ora-1">
              <driver-ref>oracle</driver-ref>
              <jdbc-url>jdbc:oracle:thin:@//10.0.0.9:1521/ORCL</jdbc-url>
              <driver-properties>
                <property name="user" value="scott" />
                <property name="password" value="Tiger#2027" />
              </driver-properties>
            </data-source>
        </component></project>"#;
        let b = parse_datagrip_xml(xml, None, None).unwrap();
        assert_eq!(b.connections.len(), 1);
        assert_eq!(b.connections[0].password.as_ref().unwrap().as_str(), "Tiger#2027");
        assert!(!serde_json::to_string(&b.connections[0].profile)
            .unwrap()
            .contains("Tiger#2027"));
    }

    #[test]
    fn test_tableplus_uuid_map_and_single_object_formats() {
        let map_json = r#"{
            "uuid-a": { "ConnectionName": "Map-PG", "Driver": "PostgreSQL", "ServerAddress": "127.0.0.1", "DatabaseName": "app" },
            "uuid-b": { "ConnectionName": "Map-MySQL", "Driver": "MySQL", "ServerAddress": "127.0.0.2", "DatabaseName": "crm" }
        }"#;
        let b = parse_tableplus_or_sequel(map_json, None).unwrap();
        assert_eq!(b.connections.len(), 2);

        let single_json = r#"{ "ConnectionName": "Single-CH", "Driver": "ClickHouse", "ServerAddress": "ch.local" }"#;
        let b2 = parse_tableplus_or_sequel(single_json, None).unwrap();
        assert_eq!(b2.connections.len(), 1);
        assert_eq!(b2.connections[0].profile.db_type, DbEngineType::ClickHouse);
    }

    #[test]
    fn test_heidisql_ini_equals_format_and_folder_skip() {
        let ini = "Servers\\FolderOnly\\Folder=1\n\
                   Servers\\FolderOnly\\PG-Node\\Host=10.5.5.1\n\
                   Servers\\FolderOnly\\PG-Node\\NetType=6\n\
                   Servers\\FolderOnly\\PG-Node\\Port=5432\n\
                   Servers\\FolderOnly\\PG-Node\\User=postgres\n";
        let b = parse_heidisql_txt(ini, None).unwrap();
        assert_eq!(b.connections.len(), 1);
        assert_eq!(b.connections[0].profile.db_type, DbEngineType::PostgreSql);
    }

    #[test]
    fn test_discover_competitor_config_files_never_panics() {
        let _ = discover_competitor_config_files();
    }
}
