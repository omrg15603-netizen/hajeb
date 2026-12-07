package com.hajeb.blocker;

interface IHajebPrivileged {
    String setPrivateDns(String host);
    String clearPrivateDns();
    String blockUninstall(String packageName);
}
