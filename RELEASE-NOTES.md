Safelight 1.5.145

- Fixed: a photo taken while the previous one was still developing could stay stuck until you took another photo (and could then get the wrong RAW). Each photo now gets its own images from the camera by their exact time stamp, so one late or missing image can't hold up or mix up the photos after it. If the camera never sends part of a photo, it is finished without it a few seconds later (from the JPEG if the RAW is missing) instead of waiting for the next shot.
