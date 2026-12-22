// Copyright 2026 Courville Software
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//      http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package com.archos.mediascraper;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.BaseColumns;

import com.archos.mediaprovider.video.VideoStore;
import com.archos.mediascraper.xml.ShowScraper4;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Links episodes to the show of their already identified siblings.
 * <p>
 * File names such as "@ADL-Drama.Show.Name.S01E01.mkv" cannot be found online because of their
 * prefix. Once one of them has been identified (typically by hand), the other files of the same
 * folder sharing the exact same parsed name belong to the same show.
 */
final class SiblingEpisodes {

    private static final Logger log = LoggerFactory.getLogger(SiblingEpisodes.class);

    private SiblingEpisodes() {
    }

    static final class Show {
        final int onlineId;
        final String name;

        Show(int onlineId, String name) {
            this.onlineId = onlineId;
            this.name = name;
        }
    }

    /**
     * @return a key identical for all episode files of one series in one folder, or null if the
     * path does not look like an episode
     */
    static String seriesKey(String path) {
        if (path == null) return null;
        int slash = path.lastIndexOf('/');
        if (slash < 0) return null;
        Map<String, String> parsed = ShowUtils.parseShowName(path.substring(slash + 1));
        if (parsed == null) return null;
        String name = parsed.get(ShowUtils.SHOW);
        if (name == null || name.isEmpty()) return null;
        // year and country tell remakes apart
        return path.substring(0, slash) + '/' + name.toLowerCase(Locale.ROOT)
                + '|' + parsed.get(ShowUtils.YEAR) + '|' + parsed.get(ShowUtils.ORIGIN);
    }

    /** LIKE pattern for everything below the folder of path, to be used with ESCAPE '\' */
    static String folderPattern(String path) {
        return path.substring(0, path.lastIndexOf('/') + 1)
                .replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    }

    private static final String WHERE_IN_FOLDER =
            VideoStore.MediaColumns.DATA + " LIKE ? ESCAPE '\\'";

    /**
     * @return the show of the identified siblings of path, or null if there is none or if they
     * do not all belong to the same show
     */
    static Show findShow(Context context, String path) {
        String key = seriesKey(path);
        if (key == null) return null;
        String[] projection = {
                VideoStore.MediaColumns.DATA,
                VideoStore.Video.VideoColumns.SCRAPER_S_ONLINE_ID,
                VideoStore.Video.VideoColumns.SCRAPER_S_NAME
        };
        Show show = null;
        try (Cursor c = context.getContentResolver().query(VideoStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                VideoStore.Video.VideoColumns.SCRAPER_EPISODE_ID + ">0 AND " + WHERE_IN_FOLDER,
                new String[] { folderPattern(path) }, null)) {
            while (c != null && c.moveToNext()) {
                String sibling = c.getString(0);
                int onlineId = c.getInt(1);
                // parsing is the costly part: skip rows which cannot change the outcome
                if (onlineId <= 0 || (show != null && show.onlineId == onlineId)) continue;
                if (path.equals(sibling) || !key.equals(seriesKey(sibling))) continue;
                if (show != null) return null; // ambiguous
                show = new Show(onlineId, c.getString(2));
            }
        }
        return show;
    }

    /** Fetches the given episode of a show which is already identified */
    static ScrapeDetailResult getDetails(Context context, Show show, Uri file, int season, int episode) {
        SearchResult match = new SearchResult(SearchResult.tvshow, show.name, show.onlineId);
        match.setFile(file);
        match.setScraper(new ShowScraper4(context));
        match.setOriginalTitle(show.name);
        match.setLanguage(Scraper.getLanguage(context));
        Bundle extra = new Bundle();
        extra.putString(ShowUtils.SEASON, String.valueOf(season));
        extra.putString(ShowUtils.EPNUM, String.valueOf(episode));
        match.setExtra(extra);

        Bundle options = new Bundle();
        options.putInt(Scraper.ITEM_REQUEST_BASIC_VIDEO, 1);
        options.putInt(Scraper.ITEM_REQUEST_SEASON, season);
        options.putInt(Scraper.ITEM_REQUEST_EPISODE, episode);
        options.putInt(Scraper.ITEM_REQUEST_ALL_EPISODES, season);
        return Scraper.getDetails(match, options);
    }

    /**
     * Puts the siblings of an episode which automatic scraping gave up on back in the queue.
     * Files whose info the user deleted are left alone.
     *
     * @return the number of files queued again
     */
    static int requeueNotFound(Context context, long videoId) {
        ContentResolver cr = context.getContentResolver();
        String path = null;
        try (Cursor c = cr.query(VideoStore.Video.Media.EXTERNAL_CONTENT_URI,
                new String[] { VideoStore.MediaColumns.DATA }, BaseColumns._ID + "=?",
                new String[] { String.valueOf(videoId) }, null)) {
            if (c != null && c.moveToFirst()) path = c.getString(0);
        }
        String key = seriesKey(path);
        if (key == null) return 0;

        List<Long> ids = new ArrayList<>();
        try (Cursor c = cr.query(VideoStore.Video.Media.EXTERNAL_CONTENT_URI,
                new String[] { BaseColumns._ID, VideoStore.MediaColumns.DATA },
                VideoStore.Video.VideoColumns.ARCHOS_MEDIA_SCRAPER_ID + "="
                        + AutoScrapeService.SCRAPER_ID_AUTO_NOT_FOUND + " AND " + WHERE_IN_FOLDER,
                new String[] { folderPattern(path) }, null)) {
            while (c != null && c.moveToNext()) {
                if (key.equals(seriesKey(c.getString(1)))) ids.add(c.getLong(0));
            }
        }

        ContentValues values = new ContentValues();
        values.put(VideoStore.Video.VideoColumns.ARCHOS_MEDIA_SCRAPER_ID, "0");
        for (long id : ids) {
            cr.update(VideoStore.Video.Media.EXTERNAL_CONTENT_URI, values, BaseColumns._ID + "=?",
                    new String[] { String.valueOf(id) });
        }
        if (log.isDebugEnabled()) log.debug("requeueNotFound: {} siblings of {}", ids.size(), path);
        return ids.size();
    }
}
