/*
 * Copyright (C) 2022 Google Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations under
 * the License.
 */

package com.google.android.accessibility.talkback.dynamicfeature;

import android.content.Context;
import androidx.annotation.Nullable;
import com.google.android.accessibility.talkback.imagecaption.ImageCaptionUtils.CaptionType;

/**
 * No dynamic feature packages are shipped or downloaded by this VieTalk build.
 *
 * This implementation deliberately reports modules as unavailable instead of simulating
 * successful downloads or marking placeholder modules as installed.
 */
public class SplitApkDownloader implements Downloader {

  @SuppressWarnings("NonFinalStaticField")
  @Nullable
  private static SplitApkDownloader instance;

  private SplitApkDownloader(Context unusedContext) {}

  public static SplitApkDownloader getInstance(Context context) {
    if (instance == null) {
      instance = new SplitApkDownloader(context);
    }
    return instance;
  }

  @Override
  public String getModuleName(CaptionType captionType) {
    return "";
  }

  @Override
  public void download(Context context, String... moduleNames) {
    // No downloadable module is available in this build.
  }

  @Override
  public void uninstall(Context context, String... moduleNames) {
    // No downloadable module is available in this build.
  }

  @Override
  public boolean isDownloading(String moduleName) {
    return false;
  }

  @Override
  public boolean isInstalled(String moduleName) {
    return false;
  }

  @Override
  public void registerListener(DownloadStateUpdateListener listener) {}

  @Override
  public void unregisterListener(DownloadStateUpdateListener listener) {}

  @Override
  @Nullable
  public DownloadStatus getDownloadStatus(String moduleName) {
    return null;
  }

  @Override
  public void updateDownloadStatus(String moduleName, DownloadStatus status) {}

  @Override
  public void updateAllDownloadStatus() {}

  @Override
  public boolean install(Context context, CaptionType captionType) {
    return false;
  }

  @Override
  public void initialize(Context context) {}
}
