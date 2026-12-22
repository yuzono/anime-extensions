package eu.kanade.tachiyomi.animesource.model;

/**
 * Test-only JVM implementation of {@link SEpisode} prepended to unit-test runtime classpaths so
 * {@code SEpisode.create()} does not throw {@code Exception("Stub!")} outside Anikku/Aniyomi.
 */
public interface SEpisode {
    Companion Companion = new Companion();

    String getUrl();

    void setUrl(String url);

    String getName();

    void setName(String name);

    long getDate_upload();

    void setDate_upload(long dateUpload);

    float getEpisode_number();

    void setEpisode_number(float episodeNumber);

    boolean getFillermark();

    void setFillermark(boolean fillermark);

    String getScanlator();

    void setScanlator(String scanlator);

    String getSummary();

    void setSummary(String summary);

    String getPreview_url();

    void setPreview_url(String previewUrl);

    final class Companion {
        static final Companion $$INSTANCE = new Companion();

        private Companion() {}

        public SEpisode create() {
            return new Impl();
        }
    }

    final class Impl implements SEpisode {
        private String url = "";
        private String name = "";
        private long date_upload = 0L;
        private float episode_number = 0f;
        private boolean fillermark = false;
        private String scanlator;
        private String summary;
        private String preview_url;

        @Override
        public String getUrl() {
            return url;
        }

        @Override
        public void setUrl(String url) {
            this.url = url;
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public void setName(String name) {
            this.name = name;
        }

        @Override
        public long getDate_upload() {
            return date_upload;
        }

        @Override
        public void setDate_upload(long dateUpload) {
            this.date_upload = dateUpload;
        }

        @Override
        public float getEpisode_number() {
            return episode_number;
        }

        @Override
        public void setEpisode_number(float episodeNumber) {
            this.episode_number = episodeNumber;
        }

        @Override
        public boolean getFillermark() {
            return fillermark;
        }

        @Override
        public void setFillermark(boolean fillermark) {
            this.fillermark = fillermark;
        }

        @Override
        public String getScanlator() {
            return scanlator;
        }

        @Override
        public void setScanlator(String scanlator) {
            this.scanlator = scanlator;
        }

        @Override
        public String getSummary() {
            return summary;
        }

        @Override
        public void setSummary(String summary) {
            this.summary = summary;
        }

        @Override
        public String getPreview_url() {
            return preview_url;
        }

        @Override
        public void setPreview_url(String previewUrl) {
            this.preview_url = previewUrl;
        }
    }
}
