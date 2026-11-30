package com.sharewithus.ui;

import com.sharewithus.transfer.GroupFileService;

/**
 * Top-level package alias for {@link com.sharewithus.ui.components.FileUploadBar}.
 */
public class FileUploadBar extends com.sharewithus.ui.components.FileUploadBar {

    public FileUploadBar(GroupFileService groupFileService) {
        super(groupFileService);
    }
}
