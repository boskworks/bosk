FROM mongo:9.0.8
COPY start-multi-node-mongo.sh /usr/local/bin/start-multi-node-mongo.sh
RUN chmod +x /usr/local/bin/start-multi-node-mongo.sh
ENTRYPOINT ["/usr/local/bin/start-multi-node-mongo.sh"]
