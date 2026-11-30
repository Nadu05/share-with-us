package com.sharewithus.ui;

import com.sharewithus.common.SessionProvider;
import com.sharewithus.common.TokenRequester;
import com.sharewithus.gateway.DownloadTokenService;
import com.sharewithus.saved.SavedItemService;
import com.sharewithus.transfer.FileRecord;

/**
 * Top-level package alias for {@link com.sharewithus.ui.components.GroupFileCard}.
 */
public class GroupFileCard extends com.sharewithus.ui.components.GroupFileCard {

    public GroupFileCard(
            FileRecord record,
            String senderDisplayName,
            String roomHostIp,
            SavedItemService savedItemService,
            SessionProvider sessionProvider,
            DownloadTokenService downloadTokenService,
            TokenRequester tokenRequester
    ) {
        super(record, senderDisplayName, roomHostIp, savedItemService, sessionProvider, downloadTokenService, tokenRequester);
    }
}
