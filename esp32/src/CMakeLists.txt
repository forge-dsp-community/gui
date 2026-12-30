idf_component_register(SRCS "main.c" "ota.c"
                       INCLUDE_DIRS "."
                       EMBED_FILES "../web/index.html.gz" "update.html")
